# Keeping 결제 흐름 검증 — 실행 과정 기록 (1차·2차)

2026-12-08에 진행한 결제 흐름 검증을 **어디서, 어떤 명령으로, 어떤 결과가 나왔고, 그걸 보고 무엇을 판단했는지** 순서대로 기록한 문서.

- 결과 요약: [1차 보고서](payment-flow-test-report.md), [2차 보고서](payment-flow-test-report-2.md)
- 원본 응답·로그: `docs/test-results/payment-flow-2026-12-08/raw/`, `docs/test-results/payment-flow-2026-12-08-round2/raw/`
- 이 문서에서는 MySQL root 비밀번호를 `<DB_PW>`로 가렸음

## 작업 환경

| 구분 | 설명 |
|---|---|
| **[로컬]** | 내 PC(Windows)에 연결된 작업용 Linux 셸. `C:\Projects\keeping\backend`, `C:\Users\key` 폴더가 마운트돼 있음 |
| **[EC2]** | `13.209.48.146` (All-in-One, `ec2-user`). monolith·qr-service·mysql·redis 컨테이너가 한 호스트에 있음 |

모든 테스트 명령은 [EC2] 안에서 `localhost` 기준으로 실행함. [로컬]은 ssh 접속, 코드 확인, 결과 파일 회수에만 씀.

---

# 0. 접속 준비

### 0-1. ssh 경로 확인 — [로컬]
```bash
which ssh
timeout 8 bash -c 'echo > /dev/tcp/13.209.48.146/22' && echo "22 OPEN"
```
- 결과: `/usr/bin/ssh`, `22 OPEN`
- 판단: 로컬 셸에서 EC2 22번 포트로 직접 나갈 수 있음 → ssh로 접속 가능

### 0-2. 키 준비와 접속 — [로컬]
키는 `C:\Users\key\keeping-2026.pem`에 있음. 마운트된 폴더는 권한을 바꿀 수 없어서 셸 홈으로 복사한 뒤 권한을 600으로 바꿈.
```bash
mkdir -p ~/.sshk
cp ~/mnt/key/keeping-2026.pem ~/.sshk/k.pem && chmod 600 ~/.sshk/k.pem
ssh -i ~/.sshk/k.pem -o StrictHostKeyChecking=accept-new ec2-user@13.209.48.146 \
  'hostname; docker ps --format "{{.Names}}\t{{.Status}}"'
```
- 결과: `ip-172-31-47-217...`, 컨테이너 `keeping-qr-service`, `keeping-monolith`, `keeping-mysql`, `keeping-redis` 모두 `Up (healthy)`
- 판단: 계획서의 All-in-One 전제가 맞음

### 0-3. 접속이 가끔 끊기는 문제 — [로컬]
테스트 중 `Connection timed out during banner exchange`가 몇 번 발생함. 그래서 재시도 래퍼(`~/.sshk/s.sh`)를 만들어 이후 모든 접속에 씀.
```bash
# ~/.sshk/s.sh : 접속 실패(exit 255)면 최대 4번 재시도
ssh -i ~/.sshk/k.pem -o ConnectTimeout=15 -o ConnectionAttempts=2 -o ServerAliveInterval=15 \
    ec2-user@13.209.48.146 "$@"
```

---

# 1차 테스트 (T1~T7)

## 1-1. 사전 점검 — [EC2]

### backdoor 설정 확인
```bash
docker inspect keeping-qr-service --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -iE 'PROFILE|BACKDOOR'
docker inspect keeping-monolith   --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -iE 'PROFILE|BACKDOOR'
```
- 결과: 두 컨테이너 모두 `LOADTEST_BACKDOOR_ENABLED=true`, monolith는 `prod,loadtest`
- 판단: `X-Test-User-Id`/`X-Test-User-Role` 헤더로 인증할 수 있음

### 테스트 데이터 확인
```bash
docker exec keeping-mysql mysql -uroot -p<DB_PW> ssafy_fintech_db \
  -e "SELECT balance FROM wallet_store_balance WHERE wallet_id=1 AND store_id=1;"
```
- 결과: `ERROR 1146: Table 'ssafy_fintech_db.wallet_store_balance' doesn't exist`
- 판단: 계획서의 테이블명이 실제와 다름 → `SHOW TABLES`로 실제 이름 확인

```bash
docker exec keeping-mysql mysql -uroot -p<DB_PW> ssafy_fintech_db -e "SHOW TABLES;"
```
- 결과: `wallet_store_balances`, `wallet_lot_moves`, `menus`, `wallets` (복수형)
- 판단: 이후 모든 쿼리를 실제 테이블명으로 고쳐서 실행

```bash
docker exec keeping-mysql mysql -uroot -p<DB_PW> ssafy_fintech_db -e "
SELECT * FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1;
SELECT menu_id, menu_name, price FROM menus WHERE menu_id=1;
SELECT customer_id, failed_count, locked_until FROM customer_pin_auth WHERE customer_id=1;
SELECT lot_status, COUNT(*), SUM(amount_remaining) FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 GROUP BY lot_status;"
docker exec keeping-mysql mysql -uroot -p<DB_PW> payment_service -e "SELECT status, COUNT(*) FROM payment_intent GROUP BY status;"
```
- 결과: 잔액 99,975,500 / 메뉴1 3,500원 / PIN 실패 0, 잠금 없음 / ACTIVE Lot **1개** / payment_intent에 APPROVED 1건
- 판단:
  - 데이터는 계획서와 같음
  - Lot이 1개라 T4의 "오래된 Lot부터 소진"은 순서까지 검증할 수 없음 → 보고서에 한계로 적기로 함
  - "payment_service는 truncate 완료" 전제와 달리 1건이 남아 있음 → 기록만 하고 진행

## 1-2. 테스트 스크립트 작성 — [EC2] `/tmp/pft/run.sh`
계획서의 curl을 그대로 쓰되, 결과를 파일로 남기고 HTTP 상태 코드도 기록하도록 함수로 묶음.
```bash
# call 이름 METHOD URL 역할 [멱등키] [body] → 이름.json(응답), 이름.code(HTTP 코드) 저장
call(){ ... curl -s -o $n.json -w "%{http_code}" -X $m \
          -H "Content-Type: application/json" -H "X-Test-User-Id: 1" -H "X-Test-User-Role: $r" \
          [-H "Idempotency-Key: $k"] [-d "$b"] "$u" > $n.code; }
# mkintent 접두어 : QR 생성(CUSTOMER) → 스캔(OWNER) → initiate(OWNER)까지 한 번에
bal(){ mysql ... -e "SELECT balance FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1;"; }
```
실행: `/tmp/pft/run.sh main | tee main.log` (T1~T4), `run.sh t5`, `run.sh t7`

## 1-3. T1 정상 결제 — [EC2]
```bash
curl -X POST localhost:8081/api/qr                 -H "X-Test-User-Role: CUSTOMER" -d '{"walletId":1,"bindStoreId":1}'
curl -X POST localhost:8081/api/qr/{tokenId}/scan  -H "X-Test-User-Role: OWNER"
curl -X POST localhost:8081/cpqr/{sessionToken}/initiate -H "X-Test-User-Role: OWNER" -H "Idempotency-Key: {uuid}" \
     -d '{"storeId":1,"orderItems":[{"menuId":1,"quantity":1}]}'
curl -X POST localhost:8081/payments/{intentId}/approve  -H "X-Test-User-Role: CUSTOMER" -H "Idempotency-Key: {IDEM_KEY2}" \
     -d '{"pin":"123456"}'
```
- 결과: 201 → 200 → 201(`status: PENDING`) → 200(`status: APPROVED`, amount 3500), 잔액 99,975,500 → 99,972,000
- 판단: 4단계 파이프라인 정상, PASS
- 덤으로 발견: 응답의 `items[].name`이 `ë©”ë‰´1`로 깨짐 → 나중에 원인 확인(1-9)

## 1-4. T2 같은 키 재호출 — [EC2]
```bash
# T1과 같은 IDEM_KEY2, 같은 body
curl -X POST localhost:8081/payments/{intentId}/approve -H "Idempotency-Key: {IDEM_KEY2}" -d '{"pin":"123456"}'
```
- 결과: 200, message `이전에 처리된 요청의 결과입니다.`, approvedAt이 T1과 같음, 잔액 그대로
- 판단: 응답 스냅샷 재생 동작, 추가 차감 없음 → PASS

## 1-5. T3 같은 키 + 다른 body — [EC2]
```bash
curl -X POST localhost:8081/payments/{intentId}/approve -H "Idempotency-Key: {IDEM_KEY2}" -d '{"pin":"654321"}'
```
- 결과: 409 `Idempotency-Key 충돌: 요청 내용이 처음과 다릅니다.`, 잔액 그대로
- 판단: body 해시 불일치를 감지함 → PASS. 응답에 에러 코드 필드가 없어 message로만 구분된다는 점은 개선 사항으로 기록

## 1-6. T4 잔액·Lot — [EC2]
```bash
mysql ... -e "SELECT lot_id, amount_total, amount_remaining, acquired_at FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at;"
mysql ... -e "SELECT * FROM wallet_lot_moves ORDER BY move_id DESC LIMIT 5;"
```
- 결과: lot 1 remaining 99,975,500 → 99,972,000, move `delta=-3500, transaction_id=299408`
- 판단: 차감과 이력은 정확함. Lot이 1개라 FIFO 순서는 미검증 → 부분 PASS (2차 T9에서 보완)

## 1-7. T5 동시 approve — [EC2]
```bash
# 새 intent 생성 후, 서로 다른 멱등키로 백그라운드 동시 발사
call T5_a POST .../payments/{intentId}/approve CUSTOMER {IDEM_A} '{"pin":"123456"}' &
call T5_b POST .../payments/{intentId}/approve CUSTOMER {IDEM_B} '{"pin":"123456"}' &
wait
```
- 결과: A 409 `결제 요청 상태가 승인 가능 상태가 아닙니다.`, B 200 APPROVED, 잔액 -3,500(1회)
- 여기서 그치지 않고 **어디서 막혔는지** 로그로 확인함:
```bash
docker logs keeping-qr-service 2>&1 | grep -E "intentId=3( |$)"
docker logs keeping-monolith   2>&1 | grep -iE "377e9e48|capture"
```
- 결과:
  - 두 요청 모두 `TX_A → PIN → FUNDS` 통과, `자금 캡처 완료`가 **두 번** 찍힘(같은 캡처 키 `377e9e48…`)
  - monolith에 `멱등성 재생: idempotencyKey=377e9e48…`
  - 늦은 쪽이 `TX_B_APPROVED` 후 `APPROVE_ORPHAN reason=OPTIMISTIC_LOCK_CONFLICT`
- 코드 확인 — [로컬]:
```bash
grep -n "nameUUIDFromBytes" qr-service/.../FundsService.java   # 캡처 키 = UUID("capture:" + publicId)
sed -n 610,700p qr-service/.../PaymentIntentService.java       # FUNDS → finalizeApproved → OptimisticLock catch
```
- 판단: 이중 차감을 막은 건 **결정적 캡처 멱등키(monolith)**이고, `@Version`은 **상태가 두 번 바뀌는 것**을 막음. 계획서의 "@Version으로 방어" 설명은 범위를 정정해야 함

## 1-8. T7 CB·복구 확인 — [EC2]
```bash
docker logs keeping-qr-service 2>&1 | grep -i 'circuit\|CircuitBreaker' | tail
curl -s localhost:8081/actuator/circuitbreakers
```
- 결과: CB 로그 없음, `/actuator/circuitbreakers`는 500
- 판단: 정상 상태에서는 CB가 로그를 남기지 않고, 해당 엔드포인트는 노출돼 있지 않음 → 다른 근거가 필요함
```bash
curl -s localhost:8081/actuator/prometheus | grep -E "^resilience4j_circuitbreaker_(state|calls_seconds_count)" | grep walletClient
```
- 결과: `walletClient`와 `walletClientRecovery`가 따로 등록돼 있고 둘 다 closed, 캡처 4건은 `walletClient`에만 집계
- 코드 확인 — [로컬]: `application.yml`의 `strict`/`recovery` 설정, `WalletClient`의 `@CircuitBreaker(name="walletClient")` + `writeRestTemplate`, `PaymentRecoveryService`의 `@CircuitBreaker(name="walletClientRecovery")` + `@Scheduled(fixedRate = 10000)`
- 판단: 인스턴스 분리는 확인됨. UNCERTAIN이 없어서 복구 동작은 미검증 → 부분 PASS (2차 T8에서 보완)

## 1-9. 메뉴명 깨짐 원인 — [EC2]
```bash
mysql ... payment_service    -e "SELECT menu_name_snap, HEX(menu_name_snap) FROM payment_intent_item ORDER BY 1 DESC LIMIT 1;"
mysql ... ssafy_fintech_db   -e "SELECT menu_name, HEX(menu_name) FROM menus WHERE menu_id=1;"
```
- 결과: 두 곳 모두 HEX `C3ABC2A9E2809DC3ABE280B0C2B431`
- 판단: `메뉴1`의 정상 UTF-8은 `EBA994EB8AB431`임. monolith 원본부터 이중 인코딩돼 있음 → 앱 버그가 아니라 **시드 데이터를 넣을 때 charset 문제**

## 1-10. T6 만료 — [EC2]
190초 대기가 필요해서 서버에서 백그라운드로 실행함.
```bash
nohup /tmp/pft/t6.sh > /tmp/pft/t6.log 2>&1 &
# t6.sh: intent 생성 → sleep 190 → approve → payment_intent 상태 조회
```
- 결과: 10:31:53 생성(만료 10:34:53) → 10:35:03 approve → **410** `결제 요청의 승인 가능 시간이 만료되었습니다.`, DB `status=EXPIRED`, 잔액 그대로
- 로그: `TX_A_EXPIRED → EXPIRED → TX_B_EXPIRED`
- 판단: PASS

## 1-11. 결과 회수 — [로컬]
```bash
scp -i ~/.sshk/k.pem 'ec2-user@13.209.48.146:/tmp/pft/*' docs/test-results/payment-flow-2026-12-08/raw/
```
보고서의 HTTP 코드(`*.code`)와 잔액(`main.log`, `t5.log`, `t6.log`의 `balance=`)을 원본과 하나씩 맞춰봄.

---

# 2차 테스트 (T7~T10)

## 2-0. 계획서 전제 확인 — [로컬] 코드 읽기
계획서는 "monolith를 멈추면 캡처가 실패해 UNCERTAIN이 생긴다"고 가정함. 실행 전에 코드로 확인함.
```bash
sed -n 560,620p qr-service/.../PaymentIntentService.java | grep -n "customerClient.verifyPin"
grep -n "token-enabled" qr-service/src/main/resources/application.yml
grep -n "cacheRepository" qr-service/.../acl/MenuClient.java
```
- 결과:
  - approve는 캡처 **전에** `customerClient.verifyPin()`으로 monolith를 호출함 (`pin.token-enabled: false`)
  - initiate의 메뉴 조회는 Redis 캐시 우선(WRITE_THROUGH)
- 판단: monolith를 멈추면 PIN 단계에서 먼저 실패하고, 캡처나 `walletClient` CB까지 가지 않음 → **캡처 타임아웃만 줄이는 방식**으로 바꾸기로 하고 승인받음

```bash
grep -n "rest-template-write" qr-service/.../config/RestTemplateConfig.java
#   @Value("${rest-template-write.read-timeout:3000}")
```
- 판단: 환경변수 `REST_TEMPLATE_WRITE_READ_TIMEOUT`으로 덮어쓸 수 있음

T9의 INSERT도 확인함 — [EC2]
```bash
mysql ... -e "SELECT COLUMN_NAME, IS_NULLABLE FROM information_schema.columns WHERE table_name='wallet_store_lot';"
```
- 결과: `origin_charge_tx_id NOT NULL`
- 판단: 계획서 INSERT는 실패함 → 더미 CHARGE 거래 2건을 같이 넣기로 하고 승인받음

## 2-1. T9 Multi-Lot FIFO — [EC2]
```bash
mysql ... ssafy_fintech_db -e "
START TRANSACTION;
INSERT INTO transactions (amount, created_at, transaction_type, transaction_unique_no, customer_id, store_id, wallet_id, refund_retry_count)
  VALUES (2000, NOW(6), 'CHARGE', 'TEST-T9-A', 1, 1, 1, 0);  SET @ta = LAST_INSERT_ID();
INSERT INTO transactions (...) VALUES (2000, NOW(6), 'CHARGE', 'TEST-T9-B', 1, 1, 1, 0);  SET @tb = LAST_INSERT_ID();
INSERT INTO wallet_store_lot (wallet_id, store_id, amount_total, amount_remaining, acquired_at, expired_at, lot_status, source_type, origin_charge_tx_id) VALUES
  (1,1,2000,2000,'2025-01-01','2027-01-01','ACTIVE','CHARGE',@ta),
  (1,1,2000,2000,'2025-06-01','2027-06-01','ACTIVE','CHARGE',@tb);
UPDATE wallet_store_balances SET balance = balance + 4000 WHERE wallet_id=1 AND store_id=1;
COMMIT;"
```
- 결과: 거래 299410·299411, lot 100001·100002 생성, 잔액 99,968,500 → 99,972,500

3,500원 결제(QR → 스캔 → initiate → approve) 후:
```bash
mysql ... -e "SELECT lot_id, amount_remaining, acquired_at FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 ORDER BY acquired_at, lot_id;"
mysql ... -e "SELECT move_id, lot_id, delta, transaction_id FROM wallet_lot_moves ORDER BY move_id DESC LIMIT 4;"
mysql ... -e "SELECT (SELECT SUM(amount_remaining) FROM wallet_store_lot WHERE wallet_id=1 AND store_id=1 AND lot_status='ACTIVE') lot_sum,
                     (SELECT balance FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1) balance;"
```
- 결과: 100001 → 0, 100002 → 500, lot 1 변화 없음 / move `100001 -2000`, `100002 -1500` (같은 tx 299412) / lot_sum = balance = 99,969,000
- 판단: 오래된 순서대로, 두 Lot에 걸쳐 소진함. 장부 합계도 일치 → PASS

## 2-2. 캡처 타임아웃 50ms 주입 — [EC2]
compose 파일을 직접 고치지 않으려고, 컨테이너의 compose 정보를 먼저 확인함.
```bash
docker inspect keeping-qr-service --format '{{json .Config.Labels}}'
```
- 결과: `project.config_files = /home/ec2-user/keeping/deploy/all-in-one/docker-compose.yml`

임시 override 파일로 qr만 다시 만듦(다른 컨테이너는 그대로).
```bash
docker logs keeping-qr-service > /tmp/pft2/qr_before_recreate.log 2>&1      # 재생성 전 로그 백업
cat > /tmp/pft2/override-t8.yml <<X
services:
  qr-service:
    environment:
      - REST_TEMPLATE_WRITE_READ_TIMEOUT=50
X
cd /home/ec2-user/keeping/deploy/all-in-one
docker compose -f docker-compose.yml -f /tmp/pft2/override-t8.yml up -d --no-deps qr-service
docker inspect keeping-qr-service --format '{{range .Config.Env}}{{println .}}{{end}}' | grep REST_TEMPLATE_WRITE
docker inspect keeping-qr-service --format '{{.State.Health.Status}}'
```
- 결과: `REST_TEMPLATE_WRITE_READ_TIMEOUT=50`, 약 40초 뒤 `healthy`, 로그에 캐시 워밍 완료(Store 100, Menu 500)
- 판단: 캡처(write)만 50ms이고 PIN(5s)·복구(10s)는 그대로인 상태가 됨

## 2-3. T8-A UNCERTAIN 복구 (monolith 정상) — [EC2]
```bash
# 새 intent → approve(최대 30초 대기)
call T8A_approve POST .../payments/{intentId}/approve CUSTOMER {uuid} '{"pin":"123456"}' 30
# 직후와 5초 간격으로 상태·잔액 확인
mysql ... payment_service -e "SELECT intent_id, status, retry_count, recovered_at FROM payment_intent WHERE intent_id=6;"
docker logs keeping-qr-service | grep -iE "UNCERTAIN|복구|선점|환불|ROLLED|Fallback"
docker logs keeping-monolith --since 3m | grep -iE "선점|환불|캡처"
```
- 결과:
  - approve **504** `서비스 응답 시간이 초과되었습니다.`, 직후 DB `UNCERTAIN`, 잔액 -3,500
  - monolith: `자금 캡처 완료 txId=299413` (실제 차감됨)
  - 3초 뒤 qr: `결제 복구 시작` → monolith `복구 선점 실패 (기존 행) status=DONE` → `환불 완료 refundTxId=299414` → qr `fromStatus=ROLLED_BACK`
  - 잔액 원복, 환불 move도 원래 Lot(lot 1 +3000, lot 100002 +500)으로 되돌아감
- 판단: "응답만 유실된 경우" 분기(선점 실패 → DONE → 환불)가 동작함 → PASS

## 2-4. T8-B 복구 중 monolith 중단 — [EC2]
복구가 먼저 돌아버리면 중단 상황을 볼 수 없어서, 복구 주기(…8.3초) 직후에 approve를 보내도록 타이밍을 맞춤. 2분이 넘게 걸려 백그라운드로 실행함.
```bash
nohup /tmp/pft2/t8b.sh > /tmp/pft2/t8b.log 2>&1 &
# t8b.sh 핵심
while [ $(( $(date +%-S) % 10 )) -ne 9 ]; do sleep 0.2; done      # 복구 tick 직후까지 대기
call T8B_approve ...                                              # → 504, UNCERTAIN
docker stop -t 5 keeping-monolith
for i in 1 2 3; do sleep 10; <상태 조회>; done                     # 중단 중 관찰
docker start keeping-monolith
until curl -s localhost:8080/actuator/health | grep -q UP; do sleep 10; <상태 조회>; done
```
- 결과:
  - 중단 중 retry_count 1 → 3, 로그 `복구 선점 Fallback … CircuitBreaker 'walletClientRecovery' is OPEN`, `서킷브레이커 OPEN: walletClientRecovery`
  - retry 5회부터 `RECOVERY_WARNING` (Slack URL 미설정으로 전송은 건너뜀)
  - 11:12:56 monolith UP → 11:12:58 retry 7에서 선점 실패(DONE) → 환불 299416 → ROLLED_BACK, 잔액 원복
- 판단: PASS. 다만 재시도 한도 10회 중 7회를 씀. 재기동이 80초쯤 걸리면 `RECOVERY_FAILED`가 될 수 있음 → 개선 사항
- 확인용 코드 — [로컬]: `PaymentRecoveryService`의 `MAX_RETRY_COUNT = 10`, `currentRetryCount >= 5`이면 경고

## 2-5. qr 원래 설정으로 되돌림 — [EC2]
```bash
curl -s localhost:8081/actuator/prometheus | grep -E "^resilience4j_circuitbreaker_(state|buffered_calls)" | grep walletClient
docker logs keeping-qr-service > /tmp/pft2/qr_t8_full.log 2>&1
cd /home/ec2-user/keeping/deploy/all-in-one && docker compose -f docker-compose.yml up -d --no-deps qr-service
docker inspect keeping-qr-service --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -c REST_TEMPLATE_WRITE_READ_TIMEOUT
```
- 결과: 재생성 전 `walletClientRecovery = half_open`(성공 2건), 재생성 후 환경변수 0개, healthy
- 판단(나중에 정정함): 처음에는 "HALF_OPEN 허용 호출 기본값이 10"이라 남아 있다고 봤음. T10에서 허용 호출이 3건으로 확인돼서, 성공 2건 뒤에 호출이 멈춰 남아 있던 것으로 정정함

## 2-6. T10-A CB 전체 전이 (운영 설정 + DB 락) — [EC2]
50ms 방식으로는 같은 프로세스에서 CLOSED 복귀를 볼 수 없어서, 운영 설정(3초) 그대로 **캡처가 쓰는 잔액 행만 잠그는** 방식을 씀. PIN 검증은 다른 테이블이라 영향이 없음.
```bash
mysql ... -e "SELECT @@innodb_lock_wait_timeout;"      # 50
nohup /tmp/pft2/t10.sh > /tmp/pft2/t10.log 2>&1 &
# t10.sh 핵심
monitor &                       # 1초마다 /actuator/prometheus의 walletClient state를 읽어 바뀔 때만 기록
mysql ... -e "START TRANSACTION;
  SELECT balance FROM wallet_store_balances WHERE wallet_id=1 AND store_id=1 FOR UPDATE;
  SELECT SLEEP(60); COMMIT;" &   # 장애 주입: 잔액 행 잠금
while CB != open; do pay; done  # approve 연속 실행 (각 호출마다 CB 상태 출력)
sleep 42                        # waitDuration(40s) 경과
for k in 1..12; do pay; CB == closed && break; done
```
- 결과:
  - f1~f10: 모두 504, 각 약 3.2초(read-timeout 3s) → 10번째 직후 **open** (buffered failed=10)
  - 호출 없이 약 40초 뒤 **half_open** → h1~h3 모두 200 → **closed**
- 문제: 락을 잡은 연결 ID를 못 읽어 `KILL`이 실패했고, 락이 SLEEP(60) 끝까지 유지됨. 그대로 관찰함
```bash
mysql ... payment_service  -e "SELECT intent_id, status, retry_count, recovery_note FROM payment_intent WHERE intent_id>=8;"
mysql ... ssafy_fintech_db -e "SELECT transaction_id, transaction_type, amount FROM transactions WHERE transaction_id>299416;"
docker logs keeping-monolith --since 8m | grep -iE "lock|선점|환불 완료|캡처 완료|Deadlock"
```
- 결과:
  - intent 8, 9: monolith `Lock wait timeout exceeded`(캡처 실패, 차감 없음) → 복구 `선점 성공` → ROLLED_BACK
  - intent 10~17: 락이 풀린 뒤 캡처 8건 차감(299417~424) → 환불 8건(299425~432) → ROLLED_BACK
  - 복구 선점 `INSERT IGNORE INTO idempotency_keys`에서 `Deadlock found` 2회, 다음 주기에 정리됨
- 판단:
  - 전이 전체(CLOSED → OPEN → 자동 HALF_OPEN → CLOSED) 확인 → PASS
  - "선점 성공" 분기도 여기서 처음 확인
  - 코드에는 `lock.timeout=3000` 힌트가 있는데(`WalletStoreBalanceRepository`) 실제로는 **50초** 대기함 → 힌트가 MySQL에서 적용되지 않음(개선 사항)
  - HALF_OPEN 3건 만에 닫히고 40초 뒤 자동 전이됨 → strict도 `default` 설정(automaticTransition, permitted 3)을 이어받는 것으로 판단, 2-5의 설명 정정

## 2-7. 수정된 계획서 반영 확인 — [로컬]
중간에 계획서가 수정됨(11:16).
```bash
ls -la docs/payment-flow-test-prompt*.md
grep -n "^## \|^### " docs/payment-flow-test-prompt-2.md
sed -n 19,50p docs/payment-flow-test-prompt-2.md      # 바뀐 배경
sed -n 441,560p docs/payment-flow-test-prompt-2.md    # T10, 마무리
```
- 확인한 내용: T8·T10이 50ms 주입 방식으로 바뀜(이미 진행 중인 방식과 같음), T7(동시 approve) 추가, T10은 50ms 상태에서 OPEN → HALF_OPEN 확인
- 판단: 크게 바뀐 게 아니라 진행 중인 T10-A는 마치고, 계획서 방식 T10-B와 새 T7을 이어서 실행하기로 함

## 2-8. T10-B 계획서 방식 (50ms) — [EC2]
```bash
docker compose -f docker-compose.yml -f /tmp/pft2/override-t8.yml up -d --no-deps qr-service   # 다시 50ms
nohup /tmp/pft2/t10b.sh > /tmp/pft2/t10b.log 2>&1 &
# approve 12건 → 50초 대기 → approve 3건, 상태는 1초마다 기록
```
- 결과:
  - 50ms 안에 끝난 캡처는 성공해서 결과가 섞임. 10번째에서 실패 3 / 성공 7 = **30%** → open
  - 11·12번째: `CircuitBreaker 'walletClient' is OPEN and does not permit further calls`, not_permitted 1 → 2
  - 40초 뒤 자동 half_open → 3건 중 1건 실패(33%) → 다시 open
  - `customerClient` CB: 성공 15건, closed 유지
```bash
mysql ... payment_service -e "SELECT intent_id, status, HEX(LEFT(recovery_note,40)) FROM payment_intent WHERE intent_id>=21 AND status<>'APPROVED';"
```
- 결과: 즉시 거부된 intent 31, 32의 note(HEX 디코딩) `선점 성공 - 캡처 미도착 확인, 톰스톤으로 차단`
- 판단: 계획서 기준 4가지(OPEN 전이, 자동 HALF_OPEN, CallNotPermitted, customerClient 독립) 모두 확인 → PASS
  - recovery_note가 터미널에서 `??`로 보인 건 mysql 클라이언트 charset 문제라 HEX로 확인함

## 2-9. 원래 설정 복구 — [EC2]
```bash
cd /home/ec2-user/keeping/deploy/all-in-one && docker compose -f docker-compose.yml up -d --no-deps qr-service
docker inspect keeping-qr-service --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -c WRITE_READ   # 0
```
- 결과: 환경변수 0개, healthy

## 2-10. T7 동시 approve — [EC2]
원래 설정(3초)에서 타이밍에 따라 결과가 달라질 수 있어 3회 반복함.
```bash
for r in 1 2 3; do
  mkintent T7_$r
  call T7_${r}_a POST .../payments/{intentId}/approve CUSTOMER {uuid_a} '{"pin":"123456"}' &
  call T7_${r}_b POST .../payments/{intentId}/approve CUSTOMER {uuid_b} '{"pin":"123456"}' &
  wait
  mysql ... -e "SELECT status, version FROM payment_intent WHERE intent_id=..."
  docker logs keeping-qr-service --since 30s | grep -E "intentId=...( |$)" | grep -oE "phase=[A-Z_]+|reason=[A-Z_]+"
done
docker logs keeping-monolith --since 2m | grep -c "멱등성 재생"
```
- 결과: 3회 모두 200 1건 + 409 1건, DB APPROVED·version=1, 잔액 회당 -3,500, 매번 `reason=OPTIMISTIC_LOCK_CONFLICT`, monolith `멱등성 재생` 3회
- 판단: PASS. 1차 T5와 같은 구조(두 요청 모두 캡처까지 감 → 차감은 캡처 키가, 상태 이중 전이는 @Version이 막음)가 3회 모두 반복됨

## 2-11. 최종 정합성 확인 — [EC2]
```bash
mkintent FIN; call FIN_approve ...      # 원복 후 정상 결제 1건
mysql ... -e "SELECT lot_sum, balance ..."
mysql ... payment_service -e "SELECT status, COUNT(*) FROM payment_intent GROUP BY status;"
```
- 결과: approve 200, lot_sum = balance = 99,913,000, APPROVED 20 / EXPIRED 1 / ROLLED_BACK 18 (UNCERTAIN·PENDING 0)
- 판단: 장애를 주입한 모든 건이 복구됐고, 장부가 맞음

## 2-12. 결과 회수와 대조 — [로컬]
```bash
scp -i ~/.sshk/k.pem 'ec2-user@13.209.48.146:/tmp/pft2/*' docs/test-results/payment-flow-2026-12-08-round2/raw/
```
보고서 숫자를 원본으로 다시 계산해서 맞춰봄.
- 승인 건수: 1차 3건 + 2차 17건(T9 1, T10-A 3, T10-B 9, T7 3, 확인 1) = APPROVED 20
- 롤백 건수: T8 2 + T10-A 10 + T10-B 6 = ROLLED_BACK 18
- 잔액: 99,969,000(T9 후) → T8 순변동 0 → -10,500(T10-A) → -31,500(T10-B) → -10,500(T7) → -3,500(확인) = 99,913,000 ✓

---

## 서버에 남긴 것

| 위치 | 내용 |
|---|---|
| EC2 `/tmp/pft/`, `/tmp/pft2/` | 테스트 스크립트, 응답, 로그 (로컬로 회수 완료. 지워도 됨) |
| EC2 `/tmp/pft2/override-t8.yml` | 50ms 주입용 임시 파일. 현재 qr은 이 파일 없이 원래 compose로 떠 있음 |
| DB | 더미 CHARGE 거래 299410·299411, lot 100001·100002 (승인받고 남겨둠) |
| compose 파일 | 수정 없음 |
