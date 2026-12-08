# Keeping 결제 흐름 검증 2차 — 미검증 항목 테스트

## 역할

1차 테스트(T1~T6)에서 미검증된 4가지 핵심 항목을 검증한다.
EC2 터미널 권한을 갖고 있으며, docker 명령으로 컨테이너 중단/재시작, MySQL 직접 조작, docker-compose.yml 편집이 가능하다.

## 배경 (1차 테스트에서 이어짐)

- EC2 All-in-One: monolith(:8080) + qr-service(:8081) 같은 호스트
- 인증: Loadtest Backdoor (`X-Test-User-Id` + `X-Test-User-Role` 헤더)
- MySQL: `docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU <DB명> -e "쿼리"`
- monolith DB: `ssafy_fintech_db`, qr-service DB: `payment_service`
- 테스트 데이터: Customer 1, Store 1, Menu 1(3500원), Wallet 1
- qr-service 포트: **8081**, monolith 포트: **8080**
- intentId 필드명: `intentId` (intentPublicId 아님)
- docker-compose 경로: 프로젝트 루트의 `docker-compose.yml`

## 미검증 항목 4가지

1. **T7. 낙관락 동시성** — 동일 Intent에 동시 approve 2건 → `@Version` 충돌 → 한쪽 409
2. **T8. UNCERTAIN 복구 흐름** — 캡처 타임아웃(50ms) 주입 → UNCERTAIN 발생 → 복구 스케줄러가 별도 RestTemplate(10s)로 자동 복구
3. **T9. Multi-Lot FIFO 소진** — Lot 2개 추가(더미 거래 포함) → 오래된 Lot부터 소진되는지 검증
4. **T10. Circuit Breaker open/half-open** — 50ms 타임아웃 상태에서 반복 approve → walletClient CB open → actuator 메트릭으로 상태 전이 확인

## ⚠️ 핵심 기술 배경 (왜 monolith 중단이 아닌 타임아웃 주입인지)

monolith를 중단하면:
- approve의 **PIN 검증**(CustomerClient → monolith)이 먼저 실패 → 캡처(WalletClient)까지 도달하지 않음
- initiate는 Redis 캐시(WRITE_THROUGH 모드)를 사용해서 monolith 불필요

따라서 **monolith는 살려두고**, qr-service의 `rest-template-write.read-timeout`만 50ms로 줄여서:
- PIN 검증: `restTemplate` (read, 5s timeout) → 정상 통과
- 캡처: `writeRestTemplate` (write, **50ms** timeout) → 타임아웃 → UNCERTAIN
- 복구: `recoveryRestTemplate` (recovery, 10s timeout) → 정상 성공

이것이 실제 운영에서 "monolith가 느려지는 장애"를 시뮬레이션하는 가장 현실적인 방법이다.

---

## 실행 순서: T9 → T7 → T8 → T10

- **T9** (Multi-Lot FIFO): monolith 정상 + 정상 타임아웃 필요
- **T7** (낙관락): monolith 정상 필요
- **T8** (UNCERTAIN 복구): 50ms 타임아웃 주입 필요 (여기서 qr-service 재기동)
- **T10** (CB 전이): 50ms 타임아웃 유지 (T8 설정 그대로 사용)
- 마지막에 원래 설정 복구

---

## T9. Multi-Lot FIFO 소진

### 목적
Lot이 2개 이상일 때 acquired_at 오름차순(가장 오래된 것부터) 소진되는지 검증.
소액 Lot 2개를 INSERT하되, `origin_charge_tx_id` NOT NULL + FK 제약을 충족하기 위해 더미 CHARGE 거래도 함께 INSERT.

### 실행 순서

```bash
echo "========================================="
echo "T9. Multi-Lot FIFO 소진 검증"
echo "========================================="

# T9-1. 현재 Lot/잔액 상태 확인
echo "[T9-1] 현재 Lot 상태:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT lot_id, amount_total, amount_remaining, acquired_at, lot_status FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at ASC;"

echo ""
echo "[T9-1b] 현재 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# T9-2. 더미 CHARGE 거래 2건 INSERT (Lot FK 충족용)
echo ""
echo "[T9-2] 더미 CHARGE 거래 2건 INSERT:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -e "
INSERT INTO transactions (wallet_id, customer_id, store_id, transaction_type, amount, transaction_unique_no)
VALUES
  (1, 1, 1, 'CHARGE', 2000, 'TEST-T9-LOT-A'),
  (1, 1, 1, 'CHARGE', 2000, 'TEST-T9-LOT-B');
SELECT LAST_INSERT_ID() AS first_tx_id;
"

# 방금 INSERT한 거래 ID 조회
TX_IDS=$(docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -N -e "
SELECT transaction_id FROM transactions WHERE transaction_unique_no IN ('TEST-T9-LOT-A','TEST-T9-LOT-B') ORDER BY transaction_id ASC;
")
TX_A=$(echo "$TX_IDS" | head -1 | tr -d '[:space:]')
TX_B=$(echo "$TX_IDS" | tail -1 | tr -d '[:space:]')
echo "거래 ID: TX_A=$TX_A, TX_B=$TX_B"

# T9-3. 소액 Lot 2개 추가 (더미 거래 참조)
# LotA: 2000원, 2025-01-01 (가장 오래된 것 → 먼저 소진되어야 함)
# LotB: 2000원, 2025-06-01 (두 번째로 오래된 것)
echo ""
echo "[T9-3] 소액 Lot 2개 INSERT (FIFO 테스트용):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -e "
INSERT INTO wallet_store_lot (wallet_id, store_id, amount_total, amount_remaining, acquired_at, expired_at, source_type, origin_charge_tx_id, lot_status)
VALUES
  (1, 1, 2000, 2000, '2025-01-01 00:00:00', '2027-01-01 00:00:00', 'CHARGE', ${TX_A}, 'ACTIVE'),
  (1, 1, 2000, 2000, '2025-06-01 00:00:00', '2027-06-01 00:00:00', 'CHARGE', ${TX_B}, 'ACTIVE');
"

# 잔액도 4000원 추가 (Lot과 Balance 동기화)
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -e "
UPDATE wallet_store_balance SET balance = balance + 4000 WHERE wallet_id=1 AND store_id=1;
"

echo "[T9-3b] INSERT 후 Lot 상태 (acquired_at 순):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT lot_id, amount_total, amount_remaining, acquired_at, lot_status, origin_charge_tx_id FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at ASC;"

echo ""
echo "[T9-3c] INSERT 후 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# T9-4. 3500원 결제 실행 (LotA 2000 + LotB 1500 소진되어야 함 — FIFO 순서)
echo ""
echo "[T9-4] 3500원 결제 (LotA 2000원 전액 + LotB 1500원 부분 소진 예상):"

QR_RESP=$(curl -s -X POST http://localhost:8081/api/qr \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -d '{"walletId": 1, "bindStoreId": 1}')
TOKEN_ID=$(echo "$QR_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])")
echo "tokenId=$TOKEN_ID"

SCAN_RESP=$(curl -s -X POST "http://localhost:8081/api/qr/${TOKEN_ID}/scan" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER")
SESSION_TOKEN=$(echo "$SCAN_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])")
echo "sessionToken=$SESSION_TOKEN"

IDEM_INIT=$(python3 -c "import uuid; print(uuid.uuid4())")
INIT_RESP=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
INTENT_ID9=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "intentId=$INTENT_ID9"

IDEM_APP=$(python3 -c "import uuid; print(uuid.uuid4())")
APPROVE_RESP=$(curl -s -X POST "http://localhost:8081/payments/${INTENT_ID9}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_APP}" \
  -d '{"pin": "123456"}')
echo "approve 응답:"
echo "$APPROVE_RESP" | python3 -m json.tool

# T9-5. FIFO 소진 결과 확인
echo ""
echo "[T9-5] 결제 후 Lot 상태 (FIFO 소진 확인):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT lot_id, amount_total, amount_remaining, acquired_at, lot_status, origin_charge_tx_id FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at ASC;"

echo ""
echo "[T9-5b] WalletLotMove 이력 (최근 5건 — Lot별 차감 내역):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT move_id, lot_id, delta, created_at FROM wallet_lot_move ORDER BY move_id DESC LIMIT 5;"

echo ""
echo "[T9-5c] 결제 후 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"
```

### 예상 결과
- LotA (2025-01-01, 2000원): amount_remaining = **0** (전액 소진), lot_status 변경 가능
- LotB (2025-06-01, 2000원): amount_remaining = **500** (1500원 소진)
- 기존 큰 Lot: 변동 없음 (LotA+B에서 3500원 충당 가능했으므로)
- WalletLotMove: 2건 — LotA에서 delta=-2000, LotB에서 delta=-1500
- 잔액: T9-3c 대비 3500원 감소

### 검증 기준
1. 가장 오래된 LotA(2025-01-01)가 먼저 전액 소진됨
2. 그 다음 LotB(2025-06-01)에서 나머지 차감됨
3. 기존 큰 Lot은 건드리지 않음
4. WalletLotMove에 Lot별 차감 이력이 정확히 기록됨

---

## T7. 낙관락 동시성 (Optimistic Lock)

### 목적
동일 PaymentIntent에 대해 동시에 2건의 approve를 보내면, `@Version` 낙관락에 의해 한쪽만 성공하고 나머지는 409(CONFLICT)가 반환되는지 검증.

### 주의사항
- 두 요청은 **서로 다른 Idempotency-Key**를 사용해야 함 (같은 키면 멱등성 계층에서 걸림)
- 타이밍이 매우 좁으므로 `&`(백그라운드)로 동시 실행. 실패 시 2~3회 재시도
- 두 요청 모두 Customer 1(PIN: 123456) 인증

### 실행 순서

```bash
echo "========================================="
echo "T7. 낙관락 동시성 검증"
echo "========================================="

# T7-1. Intent 생성 (QR → 스캔 → initiate)
QR_RESP=$(curl -s -X POST http://localhost:8081/api/qr \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -d '{"walletId": 1, "bindStoreId": 1}')
TOKEN_ID=$(echo "$QR_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])")
echo "[T7-1] tokenId=$TOKEN_ID"

SCAN_RESP=$(curl -s -X POST "http://localhost:8081/api/qr/${TOKEN_ID}/scan" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER")
SESSION_TOKEN=$(echo "$SCAN_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])")
echo "[T7-1] sessionToken=$SESSION_TOKEN"

IDEM_INIT=$(python3 -c "import uuid; print(uuid.uuid4())")
INIT_RESP=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
INTENT_ID7=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "[T7-1] intentId=$INTENT_ID7"

# T7-2. 동시 approve 2건 발사
echo ""
echo "[T7-2] 동시 approve 2건 발사 (서로 다른 Idempotency-Key):"
IDEM_A=$(python3 -c "import uuid; print(uuid.uuid4())")
IDEM_B=$(python3 -c "import uuid; print(uuid.uuid4())")

# 임시 파일로 응답 저장
curl -s -w "\nHTTP_STATUS:%{http_code}" -X POST "http://localhost:8081/payments/${INTENT_ID7}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_A}" \
  -d '{"pin": "123456"}' > /tmp/t7_resp_a.txt &
PID_A=$!

curl -s -w "\nHTTP_STATUS:%{http_code}" -X POST "http://localhost:8081/payments/${INTENT_ID7}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_B}" \
  -d '{"pin": "123456"}' > /tmp/t7_resp_b.txt &
PID_B=$!

wait $PID_A $PID_B
echo ""
echo "[T7-3] 응답 A:"
cat /tmp/t7_resp_a.txt
echo ""
echo ""
echo "[T7-3] 응답 B:"
cat /tmp/t7_resp_b.txt
echo ""

# T7-4. DB에서 Intent 상태 확인
echo ""
echo "[T7-4] Intent 최종 상태:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service \
  -e "SELECT intent_id, public_id, status, version FROM payment_intent WHERE public_id='${INTENT_ID7}';"

# T7-5. qr-service 로그에서 OptimisticLock 흔적 확인
echo ""
echo "[T7-5] 낙관락 관련 로그:"
docker logs keeping-qr-service --tail=30 2>&1 | grep -i 'optimistic\|version\|conflict\|STATUS_CONFLICT\|StaleObjectState\|ObjectOptimisticLocking'
```

### 예상 결과
- 응답 A/B 중 하나: HTTP 200 또는 201 (APPROVED 성공)
- 나머지 하나: HTTP 409 (PAYMENT_INTENT_STATUS_CONFLICT) 또는 낙관락 충돌 에러
- DB: Intent status = APPROVED, version 증가
- 로그: OptimisticLockException 또는 StaleObjectStateException 흔적

### 대안 (레이스 미발생 시)
두 요청의 타이밍이 겹치지 않아 한쪽이 이미 완료된 후 다른 쪽이 도착하면:
- 먼저 도착한 쪽: 201 APPROVED
- 나중 도착한 쪽: 409 `PAYMENT_INTENT_STATUS_CONFLICT` (이미 APPROVED라 전이 불가)
이 경우에도 "동일 Intent 이중 승인 방어"는 검증됨 — 상태 가드 + 낙관락 이중 보호의 외곽 방어(상태 가드)가 동작한 것.

### 검증 기준
1. 두 응답 중 정확히 하나만 성공 (200/201)
2. 나머지는 409 또는 에러
3. DB에 Intent가 정확히 1번만 APPROVED
4. 중복 캡처 없음 (잔액 1회만 차감)

---

## T8. UNCERTAIN 복구 흐름 (가장 중요)

### 목적
캡처 타임아웃(50ms)을 주입하여:
1. PIN 검증은 정상 통과 (restTemplate, 5s timeout)
2. 캡처만 타임아웃 (writeRestTemplate, 50ms) → Intent = UNCERTAIN
3. 복구 스케줄러가 recoveryRestTemplate (10s timeout)으로 복구 완료

이것은 **RestTemplate 용도별 분리의 실제 효과**를 증명한다.

### 사전 작업: qr-service 캡처 타임아웃 50ms로 재기동

```bash
echo "========================================="
echo "T8. UNCERTAIN 복구 흐름 검증"
echo "========================================="

# T8-0. qr-service에 캡처 타임아웃 50ms 주입
echo "[T8-0] docker-compose.yml에 write timeout 50ms 주입:"

# 현재 docker-compose.yml 위치 확인 (프로젝트 루트)
# qr-service의 environment 블록에 SPRING_APPLICATION_JSON 추가
# (rest-template-write.read-timeout만 50ms로 오버라이드, 나머지는 그대로)

# 백업
cp docker-compose.yml docker-compose.yml.bak

# SPRING_APPLICATION_JSON 환경변수 추가 (qr-service 섹션의 environment에)
# sed로 INTERNAL_AUTH_TOKEN 줄 뒤에 추가
sed -i '/INTERNAL_AUTH_TOKEN: internal-service-token-12345/a\      SPRING_APPLICATION_JSON: '\''{"rest-template-write":{"read-timeout":50}}'\''' docker-compose.yml

echo "변경 확인:"
grep -A2 'SPRING_APPLICATION_JSON' docker-compose.yml

# qr-service만 재시작 (다른 컨테이너 영향 없음)
echo ""
echo "[T8-0b] qr-service 재시작 (50ms 캡처 타임아웃 적용):"
docker compose up -d --no-deps qr-service

# 헬스체크 대기
echo "qr-service 재시작 대기..."
for i in $(seq 1 12); do
  sleep 5
  STATUS=$(curl -sf http://localhost:8081/actuator/health 2>/dev/null | python3 -c "import sys,json; print(json.load(sys.stdin).get('status',''))" 2>/dev/null || echo "DOWN")
  echo "  [$i] qr-service status=$STATUS"
  if [ "$STATUS" = "UP" ]; then
    echo "  qr-service 정상 기동!"
    break
  fi
done
```

### 본 테스트

```bash
# T8-1. 사전 준비: 잔액 스냅샷
echo ""
echo "[T8-1] 잔액 스냅샷 (캡처 전):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# T8-2. QR → 스캔 → initiate (정상 동작 — 캐시 사용, monolith 호출 없음)
QR_RESP=$(curl -s -X POST http://localhost:8081/api/qr \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -d '{"walletId": 1, "bindStoreId": 1}')
TOKEN_ID=$(echo "$QR_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])")
echo "[T8-2a] QR tokenId=$TOKEN_ID"

SCAN_RESP=$(curl -s -X POST "http://localhost:8081/api/qr/${TOKEN_ID}/scan" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER")
SESSION_TOKEN=$(echo "$SCAN_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])")
echo "[T8-2b] sessionToken=$SESSION_TOKEN"

IDEM_INIT=$(python3 -c "import uuid; print(uuid.uuid4())")
INIT_RESP=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
INTENT_ID8=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "[T8-2c] intentId=$INTENT_ID8"
echo "$INIT_RESP" | python3 -m json.tool

# T8-3. approve → PIN 통과 → 캡처 50ms 타임아웃 → UNCERTAIN 발생 예상
echo ""
echo "[T8-3] approve 시도 (PIN 통과 → 캡처 타임아웃 → UNCERTAIN 예상):"
IDEM_T8=$(python3 -c "import uuid; print(uuid.uuid4())")
APPROVE_RESP=$(curl -s --max-time 15 -X POST "http://localhost:8081/payments/${INTENT_ID8}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_T8}" \
  -d '{"pin": "123456"}')
echo "$APPROVE_RESP" | python3 -m json.tool

# T8-4. DB에서 UNCERTAIN 상태 확인
echo ""
echo "[T8-4] payment_intent에서 UNCERTAIN 상태 확인:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service \
  -e "SELECT intent_id, public_id, status, retry_count, recovery_note FROM payment_intent WHERE public_id='${INTENT_ID8}';"

# T8-5. 복구 스케줄러 대기 (10초 주기 → 20~30초면 1~2회 실행)
# 복구는 recoveryRestTemplate (10s timeout, monolith 살아있음) → 성공해야 함
echo ""
echo "[T8-5] 복구 스케줄러 대기 (30초 — recoveryRestTemplate 10s timeout으로 복구 예상)..."
sleep 30

# T8-6. 복구 후 상태 확인
echo ""
echo "[T8-6] Intent 최종 상태 (ROLLED_BACK 또는 APPROVED 예상):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service \
  -e "SELECT intent_id, public_id, status, retry_count, recovery_note, recovered_at FROM payment_intent WHERE public_id='${INTENT_ID8}';"

echo ""
echo "[T8-7] 복구 관련 로그:"
docker logs keeping-qr-service 2>&1 | grep -i 'recovery\|UNCERTAIN\|복구\|preempt\|ROLLED\|uncertain\|recoveryRestTemplate' | tail -20

echo ""
echo "[T8-8] 잔액 확인 (복구 후):"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"
```

### 예상 결과
- T8-3: approve → 에러 응답 (타임아웃/UNCERTAIN 관련)
- T8-4: status = **UNCERTAIN**, recovery_note에 "TIMEOUT" 기록
- T8-6: status = **ROLLED_BACK** (캡처가 monolith에 미도착 → 선점 성공 → 취소) 또는 **APPROVED** (50ms 안에 캡처가 monolith에 도착했을 경우)
- T8-7: 로그에 "recovery", "UNCERTAIN", "preempt" 등 복구 흔적
- T8-8: ROLLED_BACK이면 잔액 원복, APPROVED이면 3500원 차감

### 검증 기준
1. ★ UNCERTAIN 상태가 실제로 DB에 기록됨
2. ★ 복구 스케줄러가 recoveryRestTemplate(10s)로 복구 성공 → **RestTemplate 용도별 분리 증명**
3. 최종 상태가 UNCERTAIN에서 벗어남 (ROLLED_BACK 또는 APPROVED)
4. 잔액 정합성 유지

---

## T10. Circuit Breaker open/half-open 전이

### 목적
T8에서 적용한 50ms 캡처 타임아웃을 유지한 상태에서, 반복 approve로 walletClient CB의 strict 프로필(failureRate 30%, slidingWindow 10)을 열고, actuator 메트릭으로 상태 전이를 확인.

### 주의
- T8의 50ms 타임아웃 설정이 그대로 유지되어 있어야 함 (qr-service 재시작 불필요)
- strict CB: slidingWindowSize=10, minimumNumberOfCalls=10, failureRateThreshold=30%, waitDurationInOpenState=40s, automaticTransitionFromOpenToHalfOpenEnabled=true
- 각 approve는 새 Intent가 필요 (이전 Intent는 이미 UNCERTAIN/APPROVED)

### 실행 순서

```bash
echo "========================================="
echo "T10. Circuit Breaker 전이 검증"
echo "========================================="

# T10-1. 현재 CB 상태 확인 (Prometheus 메트릭)
echo "[T10-1] 현재 walletClient CB 상태:"
curl -s http://localhost:8081/actuator/prometheus 2>/dev/null | grep 'resilience4j_circuitbreaker_state\|resilience4j_circuitbreaker_calls' | grep -i wallet | head -10
echo ""
echo "CB 로그:"
docker logs keeping-qr-service --tail=10 2>&1 | grep -i 'circuit\|breaker\|OPEN\|CLOSED\|HALF'

# T10-2. 연속 approve 12건으로 walletClient CB open 유도
# 각각 새 Intent 생성 필요 (QR → scan → initiate → approve)
echo ""
echo "[T10-2] 연속 12건 approve (각각 새 Intent, 50ms 캡처 타임아웃 → 전부 실패 예상):"
for i in $(seq 1 12); do
  # QR 생성
  QR_R=$(curl -s -X POST http://localhost:8081/api/qr \
    -H "Content-Type: application/json" \
    -H "X-Test-User-Id: 1" \
    -H "X-Test-User-Role: CUSTOMER" \
    -d '{"walletId": 1, "bindStoreId": 1}')
  TID=$(echo "$QR_R" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['tokenId'])" 2>/dev/null)

  if [ -z "$TID" ]; then
    echo "  [$i] QR 생성 실패"
    continue
  fi

  # 스캔
  SCAN_R=$(curl -s -X POST "http://localhost:8081/api/qr/${TID}/scan" \
    -H "Content-Type: application/json" \
    -H "X-Test-User-Id: 1" \
    -H "X-Test-User-Role: OWNER")
  STOK=$(echo "$SCAN_R" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['sessionToken'])" 2>/dev/null)

  # Initiate
  IK=$(python3 -c "import uuid; print(uuid.uuid4())")
  INIT_R=$(curl -s --max-time 10 -X POST "http://localhost:8081/cpqr/${STOK}/initiate" \
    -H "Content-Type: application/json" \
    -H "X-Test-User-Id: 1" \
    -H "X-Test-User-Role: OWNER" \
    -H "Idempotency-Key: ${IK}" \
    -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}')
  IID=$(echo "$INIT_R" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])" 2>/dev/null)

  if [ -z "$IID" ]; then
    echo "  [$i] initiate 실패 (CB가 이미 열렸을 수 있음)"
    continue
  fi

  # Approve (캡처 타임아웃 → UNCERTAIN 또는 CB OPEN 즉시 거부)
  AK=$(python3 -c "import uuid; print(uuid.uuid4())")
  APP_R=$(curl -s --max-time 10 -X POST "http://localhost:8081/payments/${IID}/approve" \
    -H "Content-Type: application/json" \
    -H "X-Test-User-Id: 1" \
    -H "X-Test-User-Role: CUSTOMER" \
    -H "Idempotency-Key: ${AK}" \
    -d '{"pin": "123456"}')
  STATUS=$(echo "$APP_R" | python3 -c "import sys,json; d=json.load(sys.stdin); print(d.get('status','?'), d.get('message','')[:60])" 2>/dev/null || echo "parse error")
  echo "  [$i] intentId=$IID → $STATUS"
done

# T10-3. CB 상태 확인 (OPEN이 되었는지)
echo ""
echo "[T10-3] walletClient CB 상태 (OPEN 예상):"
curl -s http://localhost:8081/actuator/prometheus 2>/dev/null | grep 'resilience4j_circuitbreaker_state\|resilience4j_circuitbreaker_calls' | grep -i wallet | head -10
echo ""
echo "CB 전이 로그:"
docker logs keeping-qr-service --tail=50 2>&1 | grep -i 'circuit\|OPEN\|CLOSED\|HALF\|CallNotPermitted\|state.transition\|walletClient'

# T10-4. waitDuration(40s) 경과 후 half-open 자동 전이 확인
echo ""
echo "[T10-4] waitDurationInOpenState(40s) 대기 중... (자동 half-open 전이 대기)"
sleep 45

echo ""
echo "[T10-4b] 40초 후 CB 상태 (HALF_OPEN 예상):"
curl -s http://localhost:8081/actuator/prometheus 2>/dev/null | grep 'resilience4j_circuitbreaker_state' | grep -i wallet
echo ""
docker logs keeping-qr-service --tail=20 2>&1 | grep -i 'circuit\|OPEN\|CLOSED\|HALF\|state.transition'

# T10-5. 최종 CB 로그 전체 타임라인
echo ""
echo "[T10-5] CB 전체 타임라인 로그:"
docker logs keeping-qr-service 2>&1 | grep -i 'circuit\|OPEN\|CLOSED\|HALF\|CallNotPermitted\|state.transition' | tail -30
```

### 예상 결과
- T10-2: 처음 10건은 타임아웃으로 실패 (UNCERTAIN 마킹), 이후 2건은 CB OPEN으로 즉시 거부 (`CallNotPermittedException`)
- T10-3: Prometheus 메트릭에 `resilience4j_circuitbreaker_state{name="walletClient"} = 1` (OPEN)
- T10-4b: 40초 후 `state = 2` (HALF_OPEN). 단, half-open 상태에서 permitted call이 50ms 타임아웃으로 실패하면 다시 OPEN으로 돌아갈 수 있음.

### 검증 기준
1. ★ walletClient CB가 CLOSED → OPEN으로 전이됨 (로그 또는 메트릭 증거)
2. ★ OPEN 후 40초 뒤 HALF_OPEN 자동 전이 (automaticTransition 설정 증명)
3. CallNotPermittedException 발생 로그 (CB가 호출 자체를 차단)
4. walletClient(strict) CB와 customerClient(default) CB가 독립 — PIN 검증은 계속 성공하는데 캡처만 CB에 걸림

---

## 마무리: 원래 설정 복구

T10 완료 후 반드시 실행:

```bash
echo "========================================="
echo "설정 복구"
echo "========================================="

# docker-compose.yml 원복
cp docker-compose.yml.bak docker-compose.yml
echo "docker-compose.yml 원복 완료"

# qr-service 재시작 (원래 3000ms 타임아웃으로)
docker compose up -d --no-deps qr-service

echo "qr-service 재시작 대기..."
for i in $(seq 1 12); do
  sleep 5
  STATUS=$(curl -sf http://localhost:8081/actuator/health 2>/dev/null | python3 -c "import sys,json; print(json.load(sys.stdin).get('status',''))" 2>/dev/null || echo "DOWN")
  echo "  [$i] qr-service status=$STATUS"
  if [ "$STATUS" = "UP" ]; then
    echo "  qr-service 정상 복구!"
    break
  fi
done

# 복구 확인: 정상 결제 1건 테스트
echo ""
echo "복구 확인: 정상 결제 테스트"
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
INTENT_ID_FIN=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")

IDEM_APP=$(python3 -c "import uuid; print(uuid.uuid4())")
APPROVE_RESP=$(curl -s -X POST "http://localhost:8081/payments/${INTENT_ID_FIN}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_APP}" \
  -d '{"pin": "123456"}')
echo "복구 후 결제 결과:"
echo "$APPROVE_RESP" | python3 -m json.tool
```

---

## 보고서 형식

1차와 동일 형식. 각 테스트별:
- 테스트명
- 결과 (PASS/FAIL/PARTIAL)
- 핵심 증거 (실제 HTTP 응답, DB 상태, 로그 발췌, actuator 메트릭)
- 검증 근거

마지막에 **이력서 매핑 업데이트**:

| 이력서 항목 | 검증 테스트 | 결과 | 근거 |
|---|---|---|---|
| `@Version` 낙관락 동시 승인 방어 | T7 | | |
| 동일 Intent 이중 승인 불가 | T7 | | |
| UNCERTAIN 상태 전이 + DB 기록 | T8 | | |
| 복구 스케줄러 10초 주기 자동 복구 | T8 | | |
| RestTemplate 용도별 분리 (write 50ms 실패, recovery 10s 성공) | T8 | | |
| 2-phase 복구 (외부 호출 분리) | T8 | | |
| preempt-then-act 복구 패턴 | T8 | | |
| Lot FIFO 선입선출 소진 | T9 | | |
| Multi-Lot 크로스 소진 (2개 Lot 걸쳐 차감) | T9 | | |
| WalletLotMove 이력 정확 기록 | T9 | | |
| Circuit Breaker strict(30%) open 전이 | T10 | | |
| CB OPEN → HALF_OPEN 자동 전이 (40s) | T10 | | |
| walletClient / customerClient CB 인스턴스 분리 | T10 | | |
| CallNotPermittedException 즉시 거부 | T10 | | |

## 중요 주의사항

1. **실행 순서 엄수**: T9 → T7 → T8 → T10 → 설정 복구. T8에서 타임아웃을 변경하므로 T9/T7은 반드시 그 전에.
2. **T8의 `SPRING_APPLICATION_JSON`**: `rest-template-write.read-timeout`만 50ms로 오버라이드. `rest-template.read-timeout`(read, 5s)과 `rest-template-recovery.read-timeout`(recovery, 10s)은 그대로 유지됨.
3. **T9의 더미 데이터**: CHARGE 거래 2건 + Lot 2건 + 잔액 +4000원. 테스트 후에도 남겨둠 (거래-Lot-잔액 합계 정합).
4. **T10의 각 approve**: 매번 새 QR → scan → initiate → approve 풀 사이클 필요. 이전 Intent 재사용 불가.
5. **T10 CB 복구**: 50ms 타임아웃 상태에서 half-open permitted call도 실패 → CB가 다시 OPEN으로 돌아갈 수 있음. 이는 정상 동작이며, "설정이 올바르게 적용됨"의 증거.
6. **마지막에 반드시 설정 복구**: `docker-compose.yml.bak`으로 원복 + qr-service 재시작 + 정상 결제 확인.
7. **monolith는 전 과정에서 중단하지 않음**. 타임아웃 주입만으로 장애를 시뮬레이션.
