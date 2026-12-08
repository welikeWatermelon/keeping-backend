# Keeping 결제 흐름 검증 3차 — 코드 수정 검증

## 역할

2차 테스트에서 발견된 3가지 코드 문제(Fix 1~3)를 수정 배포 후, 수정이 정상 동작하는지 검증한다.
EC2 터미널 권한을 갖고 있으며, docker 명령으로 컨테이너 중단/재시작, MySQL 직접 조작, docker-compose.yml 편집이 가능하다.

## 배경 (1·2차 테스트에서 이어짐)

- EC2 All-in-One: monolith(:8080) + qr-service(:8081) 같은 호스트
- 인증: Loadtest Backdoor (`X-Test-User-Id` + `X-Test-User-Role` 헤더)
- MySQL: `docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU <DB명> -e "쿼리"`
- monolith DB: `ssafy_fintech_db`, qr-service DB: `payment_service`
- 테스트 데이터: Customer 1, Store 1, Menu 1(3500원), Wallet 1
- qr-service 포트: **8081**, monolith 포트: **8080**
- intentId 필드명: `intentId` (intentPublicId 아님)
- docker-compose 경로: 프로젝트 루트의 `docker-compose.yml`

## 수정된 3가지 항목

| Fix | 내용 | 수정 파일 |
|---|---|---|
| Fix 1 | Recovery CB OPEN 시 retryCount 동결 | `PaymentRecoveryService.java` |
| Fix 2 | MySQL `innodb_lock_wait_timeout = 3` (HikariCP connection-init-sql) | `monolith application.yml` |
| Fix 3 | 환불 거래 `ref_tx_id` NULL → `refTransaction(originalTx)` 추가 | `InternalWalletService.java` |

---

## 실행 순서: T11 → T12 → T13

- **T11** (Fix 3 검증): 정상 환경에서 환불 후 `ref_tx_id` NOT NULL 확인
- **T12** (Fix 2 검증): 동시 결제로 락 경합 → 3초 내 타임아웃 확인
- **T13** (Fix 1 검증): 50ms 타임아웃 주입 → CB OPEN 상태에서 retryCount 동결 확인

---

## T11. 환불 거래 ref_tx_id 검증 (Fix 3)

### 목적
환불(REFUND) 거래 생성 시 `ref_tx_id`에 원거래 ID가 정상 기록되는지 확인.
이전에는 NULL로 저장되어 원거래-환불 추적이 불가능했음.

### 실행 순서

```bash
echo "========================================="
echo "T11. 환불 거래 ref_tx_id 검증 (Fix 3)"
echo "========================================="

# T11-1. 잔액 확인
echo "[T11-1] 현재 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# T11-2. 결제 실행 (3500원)
echo ""
echo "[T11-2] 결제 실행 (3500원):"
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
INTENT_ID11=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "intentId=$INTENT_ID11"

IDEM_APP=$(python3 -c "import uuid; print(uuid.uuid4())")
APPROVE_RESP=$(curl -s -X POST "http://localhost:8081/payments/${INTENT_ID11}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_APP}" \
  -d '{"pin": "123456"}')
echo "approve 응답:"
echo "$APPROVE_RESP" | python3 -m json.tool

# T11-3. 결제 거래 ID 확인 (가장 최근 USE 거래)
echo ""
echo "[T11-3] 방금 생성된 USE 거래 조회:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT transaction_id, transaction_type, amount, ref_tx_id FROM transactions WHERE wallet_id=1 AND store_id=1 AND transaction_type='USE' ORDER BY transaction_id DESC LIMIT 1;"

USE_TX_ID=$(docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -N \
  -e "SELECT transaction_id FROM transactions WHERE wallet_id=1 AND store_id=1 AND transaction_type='USE' ORDER BY transaction_id DESC LIMIT 1;" | tr -d '[:space:]')
echo "원거래 ID: $USE_TX_ID"

# T11-4. 환불 실행 (Internal API 직접 호출)
echo ""
echo "[T11-4] 환불 실행:"

# walletId 조회 (원거래의 wallet_id)
WALLET_ID=1
IDEM_REFUND=$(python3 -c "import uuid; print(uuid.uuid4())")
REFUND_RESP=$(curl -s -X POST "http://localhost:8080/internal/wallets/${WALLET_ID}/refund" \
  -H "Content-Type: application/json" \
  -H "X-Internal-Auth: internal-service-token-12345" \
  -H "Idempotency-Key: ${IDEM_REFUND}" \
  -d "{\"originalTransactionId\": ${USE_TX_ID}, \"amount\": 3500, \"storeId\": 1}")
echo "환불 응답:"
echo "$REFUND_RESP" | python3 -m json.tool

# T11-5. 🔑 핵심 검증: ref_tx_id가 NULL이 아닌지 확인
echo ""
echo "[T11-5] ★ 핵심 검증: REFUND 거래의 ref_tx_id 확인:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT transaction_id, transaction_type, amount, ref_tx_id FROM transactions WHERE wallet_id=1 AND store_id=1 AND transaction_type='REFUND' ORDER BY transaction_id DESC LIMIT 1;"

echo ""
echo "[T11-5b] ★ PASS 조건: ref_tx_id = ${USE_TX_ID} (원거래 ID와 일치)"
REFUND_REF=$(docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -N \
  -e "SELECT ref_tx_id FROM transactions WHERE wallet_id=1 AND store_id=1 AND transaction_type='REFUND' ORDER BY transaction_id DESC LIMIT 1;" | tr -d '[:space:]')
if [ "$REFUND_REF" = "$USE_TX_ID" ]; then
  echo "✅ T11 PASS: ref_tx_id = $REFUND_REF (원거래 $USE_TX_ID 과 일치)"
else
  echo "❌ T11 FAIL: ref_tx_id = $REFUND_REF (기대값: $USE_TX_ID)"
fi
```

### 예상 결과
- REFUND 거래의 `ref_tx_id`가 원거래 USE의 `transaction_id`와 일치
- 이전(Fix 전): `ref_tx_id = NULL`
- 이후(Fix 후): `ref_tx_id = <원거래 ID>`

---

## T12. 락 타임아웃 3초 검증 (Fix 2)

### 목적
HikariCP `connection-init-sql`로 설정한 `innodb_lock_wait_timeout = 3`이 적용되어,
비관적 락 경합 시 ~3초 내에 타임아웃이 발생하는지 확인.
이전에는 JPA 힌트가 무시되어 50초(InnoDB 기본값) 대기했음.

### ⚠️ 기술 배경

MySQL InnoDB는 `jakarta.persistence.lock.timeout` JPA 힌트를 무시한다.
대신 세션 변수 `innodb_lock_wait_timeout`으로 제어한다.
Fix 2에서 HikariCP `connection-init-sql: SET SESSION innodb_lock_wait_timeout = 3`을 추가하여,
모든 커넥션이 3초 락 타임아웃으로 동작하도록 수정했다.

### 실행 순서

```bash
echo "========================================="
echo "T12. 락 타임아웃 3초 검증 (Fix 2)"
echo "========================================="

# T12-1. 세션 변수 확인 (monolith의 HikariCP 커넥션이 3초인지)
echo "[T12-1] monolith MySQL 세션의 innodb_lock_wait_timeout 확인:"
echo "  (HikariCP 커넥션이 아닌 직접 세션이므로 참고용 — 실제 검증은 T12-3의 타이밍)"

# T12-2. 잔액 확인
echo ""
echo "[T12-2] 현재 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# T12-3. MySQL에서 직접 행 락을 잡고, 결제 시도 → 3초 내 실패 확인
echo ""
echo "[T12-3] 행 락 선점 후 결제 시도 (3초 내 타임아웃 예상):"

# 백그라운드: MySQL 세션에서 wallet_store_balance 행을 FOR UPDATE 락
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db -e "
SET SESSION innodb_lock_wait_timeout = 60;
START TRANSACTION;
SELECT * FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1 FOR UPDATE;
SELECT SLEEP(15);
COMMIT;
" &
LOCK_PID=$!
echo "행 락 선점 프로세스 PID: $LOCK_PID"
sleep 1  # 락이 잡힐 시간

# 결제 시도 (시간 측정)
echo ""
echo "[T12-3b] 결제 시도 (락 경합 발생 — 타임아웃까지 시간 측정):"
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
curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" \
  -d '{"storeId": 1, "orderItems": [{"menuId": 1, "quantity": 1}]}' > /dev/null
INTENT_ID12=$(curl -s -X POST "http://localhost:8081/cpqr/${SESSION_TOKEN}/initiate" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: OWNER" \
  -H "Idempotency-Key: ${IDEM_INIT}" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "intentId=$INTENT_ID12"

IDEM_APP=$(python3 -c "import uuid; print(uuid.uuid4())")
START_TIME=$(date +%s)
APPROVE_RESP=$(curl -s -w "\n%{http_code}" -X POST "http://localhost:8081/payments/${INTENT_ID12}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_APP}" \
  -d '{"pin": "123456"}')
END_TIME=$(date +%s)
ELAPSED=$((END_TIME - START_TIME))

HTTP_CODE=$(echo "$APPROVE_RESP" | tail -1)
BODY=$(echo "$APPROVE_RESP" | sed '$d')
echo "HTTP 상태: $HTTP_CODE"
echo "소요 시간: ${ELAPSED}초"
echo "응답:"
echo "$BODY" | python3 -m json.tool 2>/dev/null || echo "$BODY"

# 백그라운드 락 프로세스 정리
kill $LOCK_PID 2>/dev/null
wait $LOCK_PID 2>/dev/null

# T12-4. 판정
echo ""
echo "[T12-4] ★ 판정:"
if [ "$ELAPSED" -le 6 ]; then
  echo "✅ T12 PASS: 락 타임아웃이 ${ELAPSED}초 내 발생 (Fix 전에는 50초)"
  if [ "$HTTP_CODE" = "409" ] || [ "$HTTP_CODE" = "500" ]; then
    echo "   HTTP $HTTP_CODE — 락 타임아웃으로 인한 실패 응답 정상"
  fi
else
  echo "❌ T12 FAIL: ${ELAPSED}초 소요 — innodb_lock_wait_timeout=3이 적용되지 않은 것으로 보임"
fi
```

### 예상 결과
- 락 경합 시 **3~5초** 내에 타임아웃 (이전: ~50초)
- HTTP 409 (`PAYMENT_IN_PROGRESS`) 또는 500 (락 타임아웃 예외)
- 핵심: 소요시간이 6초 이하

---

## T13. Recovery CB OPEN 시 retryCount 동결 검증 (Fix 1)

### 목적
monolith가 느려 `walletClientRecovery` Circuit Breaker가 OPEN일 때,
복구 스케줄러가 retryCount를 증가시키지 않고 동결하는지 확인.
이전에는 CB OPEN 상태에서도 매 주기 retryCount가 올라가 복구 예산이 낭비됐음.

### ⚠️ 기술 배경

qr-service의 RestTemplate은 용도별 3종:
- `readRestTemplate` (read, 5s) — PIN 검증 등
- `writeRestTemplate` (write, 3s) — 캡처 (fail-fast)
- `recoveryRestTemplate` (recovery, 10s) — 복구 스케줄러

T13에서는 **recovery RestTemplate의 타임아웃도 50ms로 주입**하여 CB OPEN을 유도한다.
`SPRING_APPLICATION_JSON`으로 `rest-template-recovery.read-timeout: 50` 설정.

### 실행 순서

```bash
echo "========================================="
echo "T13. Recovery CB OPEN → retryCount 동결 검증 (Fix 1)"
echo "========================================="

# T13-0. 현재 잔액 확인 & 충분한지 체크
echo "[T13-0] 현재 잔액:"
docker exec keeping-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"

# T13-1. qr-service에 write + recovery 타임아웃 50ms 주입
echo ""
echo "[T13-1] qr-service write + recovery 타임아웃 50ms 주입:"
# docker-compose.yml의 qr-service 환경변수에 SPRING_APPLICATION_JSON 추가
docker exec qr-service sh -c 'echo "현재 SPRING_APPLICATION_JSON: $SPRING_APPLICATION_JSON"'

# qr-service 재기동 (50ms write + 50ms recovery 타임아웃)
cd ~/deploy/qr-service 2>/dev/null || cd ~/Kkeeping-qr 2>/dev/null || cd /opt/qr-service 2>/dev/null
echo "qr-service 재기동 (write=50ms, recovery=50ms)..."

# docker-compose.yml에 환경변수 오버라이드
cat > docker-compose.override.yml << 'OVERRIDE_EOF'
services:
  qr-service:
    environment:
      - SPRING_APPLICATION_JSON={"app":{"rest-template-write":{"read-timeout":50},"rest-template-recovery":{"read-timeout":50}}}
OVERRIDE_EOF

docker compose down qr-service 2>/dev/null || docker-compose stop qr-service
docker compose up -d qr-service 2>/dev/null || docker-compose up -d qr-service

echo "qr-service 재기동 대기 (30초)..."
sleep 30

# 헬스체크
for i in $(seq 1 10); do
  STATUS=$(curl -s -o /dev/null -w "%{http_code}" http://localhost:8081/actuator/health)
  if [ "$STATUS" = "200" ]; then
    echo "qr-service 기동 완료 (${i}번째 시도)"
    break
  fi
  sleep 3
done

# T13-2. UNCERTAIN 상태 Intent 생성 (write 50ms → 캡처 타임아웃)
echo ""
echo "[T13-2] UNCERTAIN Intent 생성 (write 50ms 타임아웃):"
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
INTENT_ID13=$(echo "$INIT_RESP" | python3 -c "import sys,json; print(json.load(sys.stdin)['data']['intentId'])")
echo "intentId=$INTENT_ID13"

IDEM_APP=$(python3 -c "import uuid; print(uuid.uuid4())")
APPROVE_RESP=$(curl -s -X POST "http://localhost:8081/payments/${INTENT_ID13}/approve" \
  -H "Content-Type: application/json" \
  -H "X-Test-User-Id: 1" \
  -H "X-Test-User-Role: CUSTOMER" \
  -H "Idempotency-Key: ${IDEM_APP}" \
  -d '{"pin": "123456"}')
echo "approve 응답 (UNCERTAIN 예상):"
echo "$APPROVE_RESP" | python3 -m json.tool

# T13-3. UNCERTAIN 상태 확인
echo ""
echo "[T13-3] payment_intent 상태 확인 (UNCERTAIN 예상):"
docker exec qr-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service -e "
SELECT intent_id, status, retry_count FROM payment_intent ORDER BY intent_id DESC LIMIT 3;"

# T13-4. 30초 대기 → retryCount 변화 관찰
echo ""
echo "[T13-4] 30초 대기 (복구 스케줄러 3회 주기 동안 retryCount 관찰):"

INITIAL_RETRY=$(docker exec qr-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service -N \
  -e "SELECT retry_count FROM payment_intent ORDER BY intent_id DESC LIMIT 1;" | tr -d '[:space:]')
echo "초기 retryCount: $INITIAL_RETRY"

sleep 30

AFTER_RETRY=$(docker exec qr-mysql mysql -uroot -pcSRDUDpiRMvK3KItfoMU payment_service -N \
  -e "SELECT retry_count FROM payment_intent ORDER BY intent_id DESC LIMIT 1;" | tr -d '[:space:]')
echo "30초 후 retryCount: $AFTER_RETRY"

# T13-5. CB 상태 확인 (Prometheus 메트릭)
echo ""
echo "[T13-5] walletClientRecovery CB 상태:"
curl -s http://localhost:8081/actuator/prometheus | grep "resilience4j_circuitbreaker_state" | grep "walletClientRecovery" || echo "(메트릭 없음)"

# T13-6. qr-service 로그에서 "retryCount 동결" 메시지 확인
echo ""
echo "[T13-6] ★ 핵심 검증: qr-service 로그에서 'retryCount 동결' 확인:"
docker logs qr-service --since 60s 2>&1 | grep -i "retryCount 동결" | tail -5
docker logs qr-service --since 60s 2>&1 | grep -i "CB OPEN" | tail -5

# T13-7. 판정
echo ""
echo "[T13-7] ★ 판정:"
RETRY_DIFF=$((AFTER_RETRY - INITIAL_RETRY))
echo "retryCount 증가량: $RETRY_DIFF (30초/3주기 동안)"

if [ "$RETRY_DIFF" -le 1 ]; then
  echo "✅ T13 PASS: retryCount가 동결됨 (증가량=$RETRY_DIFF, CB OPEN 상태에서 예산 보호)"
else
  echo "❌ T13 FAIL: retryCount가 $RETRY_DIFF 증가 — CB OPEN 동결이 작동하지 않음"
fi
```

### 예상 결과
- approve 시 UNCERTAIN 발생 (write 50ms 타임아웃)
- recovery도 50ms라 복구 실패 → CB OPEN 전이
- **CB OPEN 동안 retryCount가 증가하지 않음** (동결)
- 로그에 "Recovery CB OPEN — retryCount 동결" 메시지 출력
- Fix 전: 30초 동안 retryCount +3, Fix 후: retryCount +0~1

---

## 마무리: 원래 설정 복구

```bash
echo "========================================="
echo "설정 복구"
echo "========================================="

# override 파일 제거 + qr-service 재기동
rm -f docker-compose.override.yml
docker compose down qr-service 2>/dev/null || docker-compose stop qr-service
docker compose up -d qr-service 2>/dev/null || docker-compose up -d qr-service

echo "qr-service 원래 설정으로 재기동 대기 (30초)..."
sleep 30

# 헬스체크
for i in $(seq 1 10); do
  STATUS=$(curl -s -o /dev/null -w "%{http_code}" http://localhost:8081/actuator/health)
  if [ "$STATUS" = "200" ]; then
    echo "✅ qr-service 정상 복구 완료"
    break
  fi
  sleep 3
done

echo ""
echo "========================================="
echo "3차 테스트 완료"
echo "========================================="
```

---

## 결과 보고 형식

각 테스트 항목별로 아래 형식으로 보고:

```
### T11. 환불 ref_tx_id (Fix 3)
- 결과: PASS / FAIL
- ref_tx_id 값: (실제 값)
- 원거래 ID: (실제 값)
- 비고: (특이사항)

### T12. 락 타임아웃 3초 (Fix 2)
- 결과: PASS / FAIL
- 소요시간: (N초)
- HTTP 상태: (코드)
- 비고: (특이사항)

### T13. CB OPEN retryCount 동결 (Fix 1)
- 결과: PASS / FAIL
- 초기 retryCount: (N)
- 30초 후 retryCount: (N)
- 증가량: (N)
- CB 상태: (OPEN/CLOSED/HALF_OPEN)
- 로그 'retryCount 동결' 출력 여부: (Y/N)
- 비고: (특이사항)
```
