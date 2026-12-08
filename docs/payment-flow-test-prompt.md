# Keeping 결제 흐름 검증 — AI 위임 프롬프트

## 역할

너는 Keeping 백엔드의 결제 흐름 검증 테스트를 EC2 서버에서 실행하고, 결과 보고서를 작성하는 역할이야.
모든 테스트를 직접 실행하고, 결과를 수집해서 최종 보고서를 만들어줘.

## 배경

- **Keeping**: QR 기반 선결제(포인트) 플랫폼
- **아키텍처**: monolith(:8080) + qr-service(:8081), 같은 EC2에서 Docker로 동작
- **인증**: Loadtest Backdoor 모드 — `X-Test-User-Id` + `X-Test-User-Role` 헤더 동시 필요
- **DB**: monolith → `ssafy_fintech_db` (keeping-mysql), qr-service → `payment_service` (keeping-mysql)
- **MySQL 접속**: `docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU <DB명> -e "쿼리"`
- **qr-service DB** (payment_service)는 truncate 완료된 깨끗한 상태

### 테스트 데이터 (monolith DB)

| 엔티티 | ID | 주요 값 |
|---|---|---|
| Customer | 1 | "고객1" |
| Store | 1 | "매장1", owner_id=1 |
| Menu | 1 | "메뉴1", 3,500원, store_id=1 |
| Wallet | 1 | customer_id=1, INDIVIDUAL |
| WalletStoreBalance | wallet_id=1, store_id=1 | 잔액 약 99,975,500원 |

## EC2 접속

- 모든 명령은 EC2 내부에서 실행 (localhost 기준)
- SSH 접속: GitHub Secrets의 `EC2_HOST_ALLINONE`, username `ec2-user`, key `EC2_KEY`
- 또는 직접 `ssh -i <key> ec2-user@<EC2_IP>` 사용

## 실행할 테스트 (T1~T7 순서대로, T6만 마지막)

---

### T1. 정상 결제 흐름 (QR → 스캔 → initiate → approve)

**검증 대상**: 4단계 결제 파이프라인 정상 동작

```bash
# 사전: 잔액 스냅샷
echo "[T1-PRE] 잔액 스냅샷:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# 1. QR 생성 (고객)
QR_RESP=$(curl -s -X POST http://localhost:8081/api/qr \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -d '{"walletId": 1, "bindStoreId": 1}')
echo "[T1-1] QR 생성:"
echo "$QR_RESP" | python3 -m json.tool
TOKEN_ID=$(echo "$QR_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])")

# 2. QR 스캔 (점주)
SCAN_RESP=$(curl -s -X POST "http://localhost:8081/api/qr/${TOKEN_ID}/scan" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER")
echo "[T1-2] QR 스캔:"
echo "$SCAN_RESP" | python3 -m json.tool
SESSION_TOKEN=$(echo "$SCAN_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])")

# 3. 결제 의도 생성 (점주)
IDEM_KEY1=$(python3 -c "import uuid; print(uuid.uuid4())")
INIT_RESP=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_KEY1}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
echo "[T1-3] 결제 의도 생성:"
echo "$INIT_RESP" | python3 -m json.tool
INTENT_ID=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")

# 4. 결제 승인 (고객)
IDEM_KEY2=$(python3 -c "import uuid; print(uuid.uuid4())")
echo "[T1-4] 결제 승인:"
APPROVE_RESP=$(curl -s -X POST "http://localhost:8081/payments/${INTENT_ID}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_KEY2}" \
  -d '{"pin": "123456"}')
echo "$APPROVE_RESP" | python3 -m json.tool
```

**예상 결과**: QR 201 → 스캔 200 → initiate 201 (PENDING) → approve 200 (APPROVED)
**검증 기준**: status 필드가 PENDING → APPROVED 전이, amount=3500

---

### T2. 멱등성 replay — 동일 키 재호출

**검증 대상**: Idempotency-Key 응답 스냅샷 재생, 중복 차감 방지

```bash
# T1의 IDEM_KEY2, INTENT_ID 변수가 살아있어야 함
echo "[T2] 멱등성 replay (동일 Idempotency-Key로 재호출):"
curl -s -X POST "http://localhost:8081/payments/${INTENT_ID}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_KEY2}" \
  -d '{"pin": "123456"}' | python3 -m json.tool
```

**예상 결과**: HTTP 200, 동일 응답 body (status=APPROVED), message에 "이전에 처리된 요청의 결과입니다" 포함
**검증 기준**: 중복 호출에도 잔액 추가 차감 없음 + 동일 intentId 반환

---

### T3. 멱등성 본문 충돌 — 동일 키 + 다른 body

**검증 대상**: 같은 Idempotency-Key에 다른 PIN으로 요청 시 409 거부

```bash
echo "[T3] 멱등성 본문 충돌 (동일 키 + 다른 PIN):"
curl -s -X POST "http://localhost:8081/payments/${INTENT_ID}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_KEY2}" \
  -d '{"pin": "654321"}' | python3 -m json.tool
```

**예상 결과**: HTTP 409, IDEMPOTENCY_BODY_CONFLICT 에러
**검증 기준**: 동일 멱등키 + 다른 본문 → canonical body SHA-256 불일치 감지

---

### T4. 잔액 차감 + Lot FIFO 검증

**검증 대상**: WalletStoreBalance 차감, WalletStoreLot 선입선출 소진

```bash
echo "[T4-1] 잔액 확인 (T1 결제 후):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

echo "[T4-2] Lot FIFO 확인 (가장 오래된 Lot부터 차감):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT lot_id, amount_total, amount_remaining, acquired_at FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at ASC LIMIT 5;"

echo "[T4-3] WalletLotMove 이력 확인:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT * FROM wallet_lot_move ORDER BY id DESC LIMIT 5;"
```

**예상 결과**: 잔액이 T1-PRE 대비 3,500원 감소. 가장 오래된 ACTIVE Lot의 amount_remaining 감소. WalletLotMove에 delta=-3500 기록.
**검증 기준**: Balance 차감 + FIFO(acquiredAt ASC) 순서 소진 + move 이력 존재

---

### T5. 동시 결제 — 낙관락(@Version) 충돌

**검증 대상**: 동일 Intent에 동시 approve → 하나만 성공, 나머지 409

```bash
# 새 결제 의도 생성 (T5 전용)
QR_RESP=$(curl -s -X POST http://localhost:8081/api/qr \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -d '{"walletId": 1, "bindStoreId": 1}')
TOKEN_ID=$(echo "$QR_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])")

SCAN_RESP=$(curl -s -X POST "http://localhost:8081/api/qr/${TOKEN_ID}/scan" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER")
SESSION_TOKEN=$(echo "$SCAN_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])")

IDEM_INIT=$(python3 -c "import uuid; print(uuid.uuid4())")
INIT_RESP=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
INTENT_ID5=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "[T5] Intent 생성: $INTENT_ID5"

# 잔액 스냅샷
echo "[T5-PRE] 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# 동시 approve 2건 (서로 다른 멱등키)
IDEM_A=$(python3 -c "import uuid; print(uuid.uuid4())")
IDEM_B=$(python3 -c "import uuid; print(uuid.uuid4())")

echo "[T5] 동시 approve 발사:"
curl -s -X POST "http://localhost:8081/payments/${INTENT_ID5}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_A}" \
  -d '{"pin": "123456"}' > /tmp/t5_a.json &
curl -s -X POST "http://localhost:8081/payments/${INTENT_ID5}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_B}" \
  -d '{"pin": "123456"}' > /tmp/t5_b.json &
wait

echo "[T5-A]:"
cat /tmp/t5_a.json | python3 -m json.tool
echo "[T5-B]:"
cat /tmp/t5_b.json | python3 -m json.tool

echo "[T5-POST] 잔액 (3500원만 추가 차감이어야 함):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"
```

**예상 결과**: 하나는 200 (APPROVED), 다른 하나는 409 (PAYMENT_INTENT_STATUS_CONFLICT 또는 FUNDS 에러)
**검증 기준**: 잔액이 3,500원만 추가 차감 (중복 차감 방지 확인)

---

### T7. Circuit Breaker / UNCERTAIN 로그 검증

**검증 대상**: CB 인스턴스 분리(strict vs recovery) + 복구 스케줄러 동작 확인

```bash
echo "[T7-1] 현재 UNCERTAIN Intent 조회:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service \
  -e "SELECT intent_id, public_id, status, retry_count, recovery_note FROM payment_intent WHERE status='UNCERTAIN';"

echo "[T7-2] PaymentRecoveryService 스케줄러 로그:"
docker logs keeping-qr-service 2>&1 | grep -i 'recovery\|UNCERTAIN' | tail -10

echo "[T7-3] Circuit Breaker 로그:"
docker logs keeping-qr-service 2>&1 | grep -i 'circuit\|CircuitBreaker' | tail -10

echo "[T7-4] Resilience4j 설정 로그:"
docker logs keeping-qr-service 2>&1 | grep -i 'resilience\|strict\|recovery\|walletClient' | tail -10

echo "[T7-5] RestTemplate 분리 확인:"
docker logs keeping-qr-service 2>&1 | grep -i 'RestTemplate\|read\|write\|recovery' | head -10
```

**검증 기준**: CB 인스턴스가 strict(결제용)과 recovery(복구용)으로 분리됨을 로그/설정으로 확인. UNCERTAIN 있으면 복구 스케줄러 10초 주기 처리 로그 확인.

---

### T6. 만료 Intent 거부 (⚠️ 마지막 실행 — 190초 대기 필요)

**검증 대상**: PENDING 상태 3분 초과 시 approve 거부

```bash
# 새 결제 의도 생성
QR_RESP=$(curl -s -X POST http://localhost:8081/api/qr \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -d '{"walletId": 1, "bindStoreId": 1}')
TOKEN_ID=$(echo "$QR_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])")

SCAN_RESP=$(curl -s -X POST "http://localhost:8081/api/qr/${TOKEN_ID}/scan" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER")
SESSION_TOKEN=$(echo "$SCAN_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])")

IDEM_INIT=$(python3 -c "import uuid; print(uuid.uuid4())")
INIT_RESP=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
INTENT_ID6=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "[T6] Intent 생성: $INTENT_ID6 — 190초 대기 시작..."

sleep 190

IDEM_EXP=$(python3 -c "import uuid; print(uuid.uuid4())")
echo "[T6] 만료 후 approve 시도:"
curl -s -X POST "http://localhost:8081/payments/${INTENT_ID6}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_EXP}" \
  -d '{"pin": "123456"}' | python3 -m json.tool

echo "[T6] Intent 최종 상태:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service \
  -e "SELECT public_id, status, expires_at FROM payment_intent WHERE public_id='${INTENT_ID6}';"
```

**예상 결과**: HTTP 410 (PAYMENT_INTENT_EXPIRED)
**검증 기준**: 만료된 Intent는 approve 불가, DB에서 status=EXPIRED 확인

---

## 보고서 형식

테스트 완료 후 아래 형식으로 보고서 작성:

```
# Keeping 결제 흐름 검증 결과 보고서

실행일: YYYY-MM-DD
환경: EC2 All-in-One (monolith:8080 + qr-service:8081)

## 종합 결과

| 테스트 | 결과 | 비고 |
|---|---|---|
| T1. 정상 결제 흐름 | PASS/FAIL | |
| T2. 멱등성 replay | PASS/FAIL | |
| T3. 본문 충돌 감지 | PASS/FAIL | |
| T4. 잔액/Lot FIFO | PASS/FAIL | |
| T5. 동시 결제 방어 | PASS/FAIL | |
| T6. 만료 거부 | PASS/FAIL | |
| T7. CB/Recovery 확인 | PASS/FAIL | |

## 상세 결과

### T1. 정상 결제 흐름
- 결과: PASS/FAIL
- QR 생성: HTTP {코드}, tokenId={값}
- QR 스캔: HTTP {코드}, sessionToken={값}
- 결제 의도: HTTP {코드}, intentId={값}, status=PENDING
- 결제 승인: HTTP {코드}, status=APPROVED, amount={값}
- 검증 근거: (왜 PASS인지)

(각 테스트별 동일 형식)

## 이력서 매핑

| 이력서 항목 | 검증 테스트 | 결과 | 근거 |
|---|---|---|---|
| 결제 멱등성 (Idempotency-Key A/B 분리) | T2, T3 | | |
| Canonical body SHA-256 충돌 감지 | T3 | | |
| Lot FIFO 선입선출 차감 | T4 | | |
| @Version 낙관락 동시성 제어 | T5 | | |
| Intent 3분 TTL 만료 처리 | T6 | | |
| Circuit Breaker strict/recovery 분리 | T7 | | |
| UNCERTAIN 복구 스케줄러 | T7 | | |
| 4단계 QR 결제 파이프라인 | T1 | | |

## 추가 개선 필요 사항

(테스트 중 발견된 이슈, 개선 제안)
```

## 중요 사항

1. 각 테스트에서 변수(TOKEN_ID, SESSION_TOKEN, INTENT_ID, IDEM_KEY 등)를 정확히 파싱해서 다음 단계에 전달할 것
2. **intentId 필드명은 `intentId`** (`intentPublicId` 아님)
3. T6는 sleep 190이 필요하므로 **가장 마지막에 실행**
4. qr-service 포트는 **8081**
5. 모든 curl에 `Content-Type: application/json` 헤더 필수
6. 테스트 실패 시 `docker logs keeping-qr-service --tail=30 2>&1`로 에러 로그 확인
7. T1~T3은 동일 세션에서 연속 실행 (변수 공유)
8. T5는 별도 Intent를 새로 생성해서 테스트
9. 각 테스트 결과의 실제 HTTP 응답 body를 보고서에 포함할 것
