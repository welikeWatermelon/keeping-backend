# Keeping 결제 흐름 검증 결과 보고서

실행일: 2026-12-08 (10:31 ~ 10:35 KST)
환경: EC2 All-in-One `13.209.48.146` (monolith:8080 + qr-service:8081, keeping-mysql / keeping-redis 공용)
실행 근거: `docs/payment-flow-test-prompt.md`
원본 로그·응답: `docs/test-results/payment-flow-2026-12-08/raw/`
실행 과정(명령·결과·판단): [payment-flow-test-procedure.md](payment-flow-test-procedure.md)

## 사전 점검

| 항목 | 확인 결과 |
|---|---|
| 컨테이너 | keeping-qr-service / keeping-monolith / keeping-mysql / keeping-redis 모두 healthy |
| backdoor | qr·monolith 모두 `LOADTEST_BACKDOOR_ENABLED=true` (monolith 프로필 `prod,loadtest`, qr 프로필 `docker`) |
| 테스트 데이터 | 잔액 99,975,500 / 메뉴1 3,500원 / wallet 1 INDIVIDUAL / PIN 실패 0회, 잠금 없음 |
| Lot | wallet 1·store 1의 ACTIVE Lot은 **1개**(lot_id=1)뿐 |
| payment_service | "truncate 완료" 전제와 달리 실행 전 APPROVED intent 1건(intent_id=1, 02:25 KST) 존재 |

**계획서와 다르게 실행한 부분**
- 테이블명이 계획서와 달라 실제 이름으로 바꿔 실행함: `wallet_store_balance` → `wallet_store_balances`, `wallet_lot_move` → `wallet_lot_moves`(정렬 컬럼 `id` → `move_id`)
- 모든 curl에 HTTP 상태 코드 기록(`-w %{http_code}`)을 추가함
- T6은 서버에서 `nohup`으로 실행함(로컬 셸의 명령 실행 시간 제한 때문). 테스트 내용과 대기 시간(190초)은 같음
- 애플리케이션 코드는 수정하지 않음

## 종합 결과

| 테스트 | 결과 | 비고 |
|---|---|---|
| T1. 정상 결제 흐름 | PASS | 201 → 200 → 201(PENDING) → 200(APPROVED), 잔액 -3,500 |
| T2. 멱등성 replay | PASS | 200, 같은 intentId, "이전에 처리된 요청의 결과입니다", 추가 차감 없음 |
| T3. 본문 충돌 감지 | PASS | 409 "Idempotency-Key 충돌", 잔액 변화 없음 |
| T4. 잔액/Lot FIFO | 부분 PASS | 차감·move 이력은 확인. ACTIVE Lot이 1개라 **FIFO 순서는 검증 불가** |
| T5. 동시 결제 방어 | PASS | 200 1건 + 409 1건, 잔액 3,500만 차감. 단 방어 지점이 계획서 설명과 다름(아래 참고) |
| T6. 만료 거부 | PASS | 410, DB status=EXPIRED |
| T7. CB/Recovery 확인 | 부분 PASS | CB 인스턴스 분리는 설정·런타임 메트릭으로 확인. UNCERTAIN 건이 없어 **복구 동작은 미검증** |

잔액 추이: 99,975,500 → (T1) 99,972,000 → (T2·T3) 변화 없음 → (T5) 99,968,500 → (T6) 변화 없음
monolith `transactions`에 이번 실행으로 생긴 USE 거래는 299408(T1), 299409(T5) **2건**으로, 승인 2건과 일치함

## 상세 결과

### T1. 정상 결제 흐름
- 결과: PASS
- QR 생성: HTTP 201, tokenId=`51440d72-b940-412a-8b82-2345b61fd419`, ttlSeconds=60
- QR 스캔: HTTP 200, sessionToken=`6dbcf347-11ef-42e9-8690-51d0b9ad517a`, ttlSeconds=180
- 결제 의도: HTTP 201, intentId=`1f1f2a71-8efb-69b0-bf6a-1f3b467c7026`, status=PENDING, expiresAt=생성+3분
- 결제 승인: HTTP 200, status=APPROVED, amount=3500, approvedAt=10:31:32.134
- 검증 근거: 응답 status가 PENDING → APPROVED로 바뀌었고, 잔액이 99,975,500 → 99,972,000(-3,500)으로 줄어듦

```json
// T1_approve (HTTP 200, 요약)
{"success":true,"status":200,"message":"결제가 승인되었습니다.",
 "data":{"intentId":"1f1f2a71-8efb-69b0-bf6a-1f3b467c7026","amount":3500,"status":"APPROVED",
         "approvedAt":"2026-12-08T10:31:32.134752016+09:00"}}
```

### T2. 멱등성 replay
- 결과: PASS
- 동일 Idempotency-Key + 동일 body 재호출 → HTTP 200, message="이전에 처리된 요청의 결과입니다."
- intentId·approvedAt이 T1 응답과 같음(스냅샷 재생), 잔액 99,972,000 그대로

### T3. 본문 충돌 감지
- 결과: PASS
- 동일 Idempotency-Key + PIN만 `654321`로 변경 → HTTP 409

```json
{"success":false,"status":409,"message":"Idempotency-Key 충돌: 요청 내용이 처음과 다릅니다.","data":null}
```
- 잔액 변화 없음
- 참고: 응답 body에 에러 코드명(`IDEMPOTENCY_BODY_CONFLICT`) 필드가 없어서, 코드명은 message로만 구분할 수 있음

### T4. 잔액 차감 + Lot FIFO
- 결과: 부분 PASS
- 잔액: 99,975,500 → 99,972,000 (-3,500)
- Lot: lot_id=1(ACTIVE, acquired_at 2026-08-22) amount_remaining 99,975,500 → 99,972,000
- move 이력: move_id=199408, delta=-3500, lot_id=1, transaction_id=299408
- 한계: 이 지갑·매장 조합의 ACTIVE Lot이 1개뿐이라, "가장 오래된 Lot부터 소진"하는 순서는 확인할 수 없음. 차감이 Lot과 move 이력에 정확히 반영된 것까지만 확인함

### T5. 동시 결제 방어
- 결과: PASS (중복 차감 없음)
- intentId=`1f1f2a71-d7f2-6ce1-bf6a-1f3b467c7026`(DB intent_id=3), 서로 다른 멱등키로 approve 2건 동시 발사
- A: HTTP 409, message="결제 요청 상태가 승인 가능 상태가 아닙니다." (PAYMENT_INTENT_STATUS_CONFLICT)
- B: HTTP 200, status=APPROVED
- 잔액: 99,972,000 → 99,968,500 (-3,500, 1회만 차감), move 이력도 1건(199409)

**실제로 어디서 막혔는지 (qr/monolith 로그 기준)**

| 시각 | 진 요청 (exec-8, 409) | 이긴 요청 (exec-10, 200) |
|---|---|---|
| 39.676 / 39.698 | TX_A 통과 | TX_A 통과 |
| 39.719 / 39.732 | PIN 통과 | PIN 통과 |
| 39.819 | | FUNDS 캡처 완료 → TX_B_APPROVED |
| 39.829 | monolith: `멱등성 재생: idempotencyKey=377e9e48…` | |
| 39.835 | FUNDS 완료(재생 응답) → TX_B_APPROVED 시도 | |
| 39.885 | `APPROVE_ORPHAN reason=OPTIMISTIC_LOCK_CONFLICT` → 409 | |

- 두 요청 모두 TX_A·PIN·FUNDS 단계까지 진행했고, **monolith 캡처를 두 번 호출함**
- 이중 차감을 막은 것은 qr의 `@Version`이 아니라 **monolith의 캡처 멱등키**임. 캡처 키가 `UUID.nameUUIDFromBytes("capture:" + publicId)`라서 같은 intent면 항상 같은 키가 나오고, 두 번째 호출은 재생 처리됨
- `@Version` 낙관락이 막은 것은 **intent 상태가 두 번 바뀌는 것**(TX_B 커밋 충돌)임
- 따라서 "@Version 낙관락으로 동시 결제 방어"라는 표현은 정확하지 않음. "결정적 캡처 멱등키로 중복 차감 방지 + @Version으로 상태 이중 전이 방지" 두 겹으로 설명하는 것이 실제 동작과 맞음

### T6. 만료 Intent 거부
- 결과: PASS
- intent 생성 10:31:53.140 (expiresAt 10:34:53.140) → 190초 후 10:35:03에 approve
- HTTP 410

```json
{"success":false,"status":410,"message":"결제 요청의 승인 가능 시간이 만료되었습니다.","data":null}
```
- 로그: `TX_A_EXPIRED` → `EXPIRED` → `TX_B_EXPIRED`
- DB: intent_id=4 status=EXPIRED, approved_at=NULL, 잔액 변화 없음

### T7. Circuit Breaker / Recovery
- 결과: 부분 PASS
- T7-1: UNCERTAIN intent 0건
- T7-2~5: 계획서의 grep으로는 CB 관련 로그가 나오지 않음(정상 상태에서는 CB가 로그를 남기지 않음). `/actuator/circuitbreakers`는 노출되지 않아 500을 반환함
- 대신 확인한 근거:
  - 설정(`qr-service/application.yml`): `walletClient` → baseConfig `strict`(실패율 30%, slowCall 2s/50%, open 40s, retry 1회), `walletClientRecovery` → baseConfig `recovery`(실패율 60%, open 15s, retry 3회·2s)
  - 코드: 결제 경로 `WalletClient.capture()`는 `@CircuitBreaker(name="walletClient")` + `writeRestTemplate`(read 3s), 복구 경로 `PaymentRecoveryService`는 `@CircuitBreaker(name="walletClientRecovery")` + `recoveryRestTemplate`(read 10s)
  - 런타임 메트릭(`/actuator/prometheus`): `walletClient`, `walletClientRecovery` 두 인스턴스가 따로 등록돼 있고 둘 다 closed. 이번 테스트의 캡처 4건은 모두 `walletClient`로만 집계됨(successful=4), `walletClientRecovery`는 0건
  - 복구 스케줄러: `@Scheduled(fixedRate = 10000)` + 기동 시 플래그 설정 로그 확인(`서버 시작 - 복구 대상 플래그 설정`)
- 미검증: UNCERTAIN 상태를 만들지 않았기 때문에, 스케줄러가 실제로 복구(확인 → 보상)를 수행하는 동작은 이번 테스트에서 확인하지 못함

## 이력서 매핑

| 이력서 항목 | 검증 테스트 | 결과 | 근거 |
|---|---|---|---|
| 결제 멱등성 (Idempotency-Key A/B 분리) | T2, T3 | 확인 | 같은 키·같은 body → 200 재생, 같은 키·다른 body → 409 |
| Canonical body SHA-256 충돌 감지 | T3 | 확인(동작) | PIN만 바꾼 body를 409로 거부. 해시 방식 자체는 응답으로는 안 보이고 코드 기준 |
| Lot FIFO 선입선출 차감 | T4 | 부분 | Lot 차감·move 이력 확인. Lot이 1개라 순서는 미검증 |
| @Version 낙관락 동시성 제어 | T5 | 확인(범위 정정 필요) | 상태 이중 전이를 막음(OPTIMISTIC_LOCK_CONFLICT). 중복 차감은 캡처 멱등키가 막음 |
| Intent 3분 TTL 만료 처리 | T6 | 확인 | 410 + DB EXPIRED |
| Circuit Breaker strict/recovery 분리 | T7 | 확인 | 설정·코드·런타임 메트릭에서 두 인스턴스 분리 |
| UNCERTAIN 복구 스케줄러 | T7 | 미검증 | 10초 주기 스케줄러 존재만 확인, 복구 실행은 미발생 |
| 4단계 QR 결제 파이프라인 | T1 | 확인 | QR → 스캔 → initiate → approve 정상 |

## 추가 개선 필요 사항

1. **T5 경로: 지는 요청도 PIN 검증과 캡처 호출까지 진행함.** TX_A가 PENDING 상태만 읽고 선점하지 않기 때문에, 동시 요청이 모두 외부 호출까지 감. 지금은 monolith 캡처 멱등키 덕분에 돈은 안전하지만, monolith 쪽 멱등 처리에 문제가 생기면 바로 이중 차감 위험이 됨. TX_A에서 `PENDING → PROCESSING` 같은 조건부 UPDATE로 먼저 선점하면 진 쪽을 외부 호출 전에 끊을 수 있음
2. **T5에서 진 요청은 결제가 실제로 승인됐는데도 409를 받음.** 클라이언트가 이를 실패로 보여주면 사용자 혼란이 생길 수 있음. 충돌 후 intent를 다시 읽어서 APPROVED면 결과를 반환하는 방식도 검토할 만함
3. **메뉴명 깨짐(시드 데이터 문제).** 응답의 `items[].name`이 `ë©”ë‰´1`로 나옴. 앱 버그가 아니라 monolith `menus.menu_name` 바이트부터 이중 인코딩돼 있음(HEX `C3ABC2A9E2809D…`). 시드 SQL을 넣을 때 클라이언트 charset을 `utf8mb4`로 지정해서 다시 넣어야 함
4. **Lot FIFO 검증용 데이터 부족.** acquired_at이 다른 ACTIVE Lot을 2개 이상 만들어 둬야 T4를 끝까지 검증할 수 있음
5. **UNCERTAIN 복구 검증 필요.** monolith 캡처 응답을 일부러 지연시켜(예: 테스트 프로필에서 `rest-template-write.read-timeout` 축소 또는 monolith 일시 정지) UNCERTAIN을 만들고, 10초 주기 복구가 실제로 처리하는지 확인하는 별도 테스트가 필요함
6. **알 수 없는 경로가 500을 반환함.** `/actuator/circuitbreakers` 요청이 404 대신 500("서버 내부 오류")으로 응답함. `GlobalExceptionHandler`의 `@ExceptionHandler(Exception.class)`가 `NoResourceFoundException`까지 잡는 것으로 보임
7. **T3 응답에 에러 코드 필드가 없음.** message 문자열로만 구분할 수 있어서, 클라이언트 분기나 자동 테스트 판정에 `code` 필드가 있으면 좋음
8. **계획서 정정.** 테이블명(복수형), "payment_service truncate 완료" 전제(실행 전 1건 존재), T5 기대 설명(@Version 단독 방어)을 실제와 맞게 고쳐야 함
9. **(보안) MySQL 3306, Redis 6379가 `0.0.0.0`으로 바인딩돼 있음.** Security Group에서 막혀 있는지 확인이 필요함. 계획서에 DB root 비밀번호가 평문으로 들어 있으니 테스트 서버 전용인지도 확인 필요
