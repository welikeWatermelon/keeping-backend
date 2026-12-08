# Keeping 결제 흐름 검증 2차 결과 보고서

실행일: 2026-12-08 (11:05 ~ 11:27 KST)
환경: EC2 All-in-One `13.209.48.146` (monolith:8080 + qr-service:8081)
실행 근거: `docs/payment-flow-test-prompt-2.md` (11:16 수정본 반영)
원본 로그·응답: `docs/test-results/payment-flow-2026-12-08-round2/raw/`
1차 보고서: `docs/payment-flow-test-report.md`
실행 과정(명령·결과·판단): [payment-flow-test-procedure.md](payment-flow-test-procedure.md)

## 종합 결과

| 테스트 | 결과 | 핵심 근거 |
|---|---|---|
| T9. Multi-Lot FIFO | PASS | LotA(2025-01) 2,000 → 0, LotB(2025-06) 2,000 → 500, 기존 Lot 변화 없음, move 2건(-2000/-1500) |
| T7. 동시 approve (낙관락) | PASS | 3회 모두 200 1건 + 409 1건, `OPTIMISTIC_LOCK_CONFLICT`, 잔액 1회만 차감 |
| T8-A. UNCERTAIN 복구 (monolith 정상) | PASS | 504 → UNCERTAIN → 3초 뒤 복구, 선점 실패(DONE) → 환불 → ROLLED_BACK, 잔액 원복 |
| T8-B. UNCERTAIN 복구 (복구 중 monolith 중단) | PASS | 중단 약 65초 동안 복구 실패와 recovery CB OPEN → 재기동 2초 뒤 retryCount 7에서 환불 → ROLLED_BACK |
| T10-A. CB 전체 전이 (운영 설정, DB 락 주입) | PASS | CLOSED → OPEN(10/10 실패) → 40초 뒤 자동 HALF_OPEN → 3건 성공 → CLOSED |
| T10-B. CB 전이 (계획서 방식, 50ms) | PASS | 실패 3/10 = 30%에서 OPEN, CallNotPermitted 2건, 40초 뒤 HALF_OPEN → 1/3 실패로 다시 OPEN |

잔액 정합성: 테스트 종료 시 ACTIVE Lot 합계 = 잔액 = **99,913,000**. 남은 intent는 APPROVED 20 / EXPIRED 1 / ROLLED_BACK 18이고, UNCERTAIN·PENDING·RECOVERY_FAILED는 0건임

## 계획서와 다르게 실행한 부분

- **장애 주입 방식:** 계획서의 `sed`로 `docker-compose.yml`을 고치는 방식 대신, compose 파일은 그대로 두고 임시 override 파일(`/tmp/pft2/override-t8.yml`, `REST_TEMPLATE_WRITE_READ_TIMEOUT=50`)로 qr만 재생성함. 원래 설정으로 되돌리는 것도 같은 compose로 qr만 재생성해서 처리함. 서버의 compose 파일은 수정하지 않음
  - 계획서의 sed 패턴(`INTERNAL_AUTH_TOKEN: internal-service-token-12345`)은 실제 compose의 `- INTERNAL_AUTH_TOKEN=${INTERNAL_AUTH_TOKEN}` 형식과 맞지 않아서, 그대로 실행했다면 아무것도 바뀌지 않았을 것임
- **테이블명:** `wallet_store_balance` → `wallet_store_balances`, `wallet_lot_move` → `wallet_lot_moves`(1차와 동일)
- **T9:** `origin_charge_tx_id`가 NOT NULL이라 더미 CHARGE 거래 2건(`TEST-T9-A`=299410, `TEST-T9-B`=299411)을 함께 넣음. 사전 승인받은 대로 남겨둠
- **T8:** monolith 정상 상태(T8-A)와 복구 중 monolith 중단(T8-B)으로 나눔. monolith 재기동 시간이 복구 재시도 한도(10회 × 10초)와 겹치기 때문
- **T10:** 계획서 방식(T10-B, 50ms)과 별도로, 운영 설정(3초) 그대로 MySQL 행 락으로 캡처만 느리게 만드는 방식(T10-A)을 추가함. 같은 프로세스 안에서 HALF_OPEN → CLOSED 복귀까지 확인하기 위해서임
- **실행 순서:** 수정본 순서는 T9 → T7 → T8 → T10이었지만, 수정본을 받은 시점에 T8·T10이 진행 중이어서 실제로는 T9 → T8 → T10 → T7 순서로 실행함. T7은 원래 설정(3초)에서 돌려서 결과에는 영향 없음
- 애플리케이션 코드는 수정하지 않음

---

## T9. Multi-Lot FIFO 소진

- 결과: PASS
- 사전: 기존 Lot 1개(lot_id=1, acquired_at 2026-08-22), 잔액 99,968,500
- 추가: lot 100001(2025-01-01, 2,000), lot 100002(2025-06-01, 2,000), 잔액 +4,000 → 99,972,500
- 결제: intent `1f1f2ac2-4afe-6593-bf6a-1f3b467c7026`, approve HTTP 200, 거래 299412

| lot_id | acquired_at | 결제 전 | 결제 후 |
|---|---|---|---|
| 100001 | 2025-01-01 | 2,000 | **0** |
| 100002 | 2025-06-01 | 2,000 | **500** |
| 1 | 2026-08-22 | 99,968,500 | 99,968,500 (변화 없음) |

| move_id | lot_id | delta | transaction_id |
|---|---|---|---|
| 199410 | 100001 | -2000 | 299412 |
| 199411 | 100002 | -1500 | 299412 |

- 잔액 99,972,500 → 99,969,000 (-3,500), ACTIVE Lot 합계와 잔액이 99,969,000으로 일치
- 검증 근거: 오래된 순서(acquired_at ASC, lot_id ASC)대로 소진했고, 두 Lot에 걸쳐 차감했으며, 하나의 거래에 Lot별 move 이력이 남음

## T7. 동시 approve (낙관락)

- 결과: PASS (3/3회)
- 같은 intent에 서로 다른 Idempotency-Key로 approve 2건을 동시에 보냄

| 회차 | intent_id | 응답 | 잔액 | DB |
|---|---|---|---|---|
| 1 | 36 | 200 / 409 | -3,500 | APPROVED, version=1 |
| 2 | 37 | 200 / 409 | -3,500 | APPROVED, version=1 |
| 3 | 38 | 409 / 200 | -3,500 | APPROVED, version=1 |

- 409 응답: `결제 요청 상태가 승인 가능 상태가 아닙니다.` (PAYMENT_INTENT_STATUS_CONFLICT)
- 3회 모두 로그 흐름이 같음: 두 요청 모두 `TX_A → PIN → FUNDS → TX_B_APPROVED`까지 진행하고, 나중에 커밋한 쪽이 `reason=OPTIMISTIC_LOCK_CONFLICT`
- monolith 로그에 `멱등성 재생`이 3회(회차마다 1회) 찍힘. 두 번째 캡처는 결정적 캡처 키로 재생 처리돼서 실제 차감은 1번뿐임
- 해석: 계획서 "대안"의 상태 가드(TX_A)로 막힌 경우는 없었음. 세 번 모두 `@Version`으로 막힘. 다만 1차 T5와 같이 **이중 차감을 막은 건 캡처 멱등키이고, `@Version`이 막은 건 상태가 두 번 바뀌는 것**임

## T8. UNCERTAIN 복구

사전 작업: qr을 `REST_TEMPLATE_WRITE_READ_TIMEOUT=50`으로 재생성. PIN(읽기 5s)과 복구(10s)는 그대로이고 캡처(write)만 50ms임

### T8-A. monolith 정상, 캡처 응답만 유실
- 결과: PASS
- intent_id=6 (`1f1f2aca-5889-6bdf-b805-21abb4dc5bf6`)

| 시각 | 이벤트 |
|---|---|
| 11:11:15.600 | monolith: `자금 캡처 완료 txId=299413` (실제 차감) |
| 11:11:15.610 | qr: 캡처 I/O 오류(50ms 초과) → Fallback |
| 11:11:15.646 | qr: `Intent UNCERTAIN 상태로 변경 reason=TIMEOUT` → 클라이언트에 **HTTP 504** `서비스 응답 시간이 초과되었습니다.` |
| 11:11:15.659 | monolith: 응답 쓰기 실패 `Connection reset by peer` (qr이 이미 끊음) |
| 11:11:18.368 | qr: `결제 복구 시작 retryCount=1` |
| 11:11:18.395 | monolith: `복구 선점 실패 (기존 행) status=DONE` |
| 11:11:18.454 | monolith: `환불 완료 refundTxId=299414, originalTxId=299413` |
| 11:11:18.495 | qr: `복구 결과 저장 완료 fromStatus=ROLLED_BACK` |

- 잔액: 99,969,000 → 99,965,500(차감) → 99,969,000(환불), 환불 move도 원래 차감된 Lot(lot 1 +3000, lot 100002 +500)으로 되돌아감
- 검증 근거: UNCERTAIN이 DB에 기록됐고, 10초 주기 스케줄러가 복구했으며, preempt-then-act의 "선점 실패 → DONE → 환불" 분기가 동작함. 캡처는 50ms로 실패했지만 복구 호출은 별도 RestTemplate(10s)로 성공함

### T8-B. UNCERTAIN 직후 monolith 중단 → 재시작
- 결과: PASS
- intent_id=7. 복구 주기 직후로 타이밍을 맞춰 approve(504, UNCERTAIN) → 11:11:49 monolith `docker stop`

| 시각 | retry_count | 상태 |
|---|---|---|
| 11:11:54 (중단 완료) | 0 | UNCERTAIN |
| 11:12:17 | - | `서킷브레이커 OPEN: walletClientRecovery` |
| 11:12:25 (monolith start) | 3 | UNCERTAIN, 복구 선점 Fallback(`CircuitBreaker 'walletClientRecovery' is OPEN`) |
| 11:12:38 | 5 | `RECOVERY_WARNING 복구 재시도 5회 이상` (Slack URL 미설정으로 전송은 건너뜀) |
| 11:12:56 | 6 | monolith health UP |
| 11:12:58 | 7 | 선점 실패(DONE) → 환불 299416 → **ROLLED_BACK** |

- 잔액: 99,965,500(차감) → 99,969,000(환불)
- 검증 근거: 장애가 이어지는 동안 복구가 반복 시도됐고, 복구 전용 CB가 별도로 열렸으며, 장애가 끝나자 자동으로 정상 처리됨
- 주의: 재시도 한도 10회 중 7회를 씀. 이번 monolith 재기동은 31초였지만, 재기동이 80초 이상 걸리면 한도를 넘어 `RECOVERY_FAILED`가 될 수 있음(개선 사항 1)

## T10. Circuit Breaker 전이

### T10-A. 운영 설정(3초) + DB 행 락으로 캡처만 느리게
- 결과: PASS
- 방법: `wallet_store_balances`(wallet 1, store 1) 행을 `SELECT … FOR UPDATE`로 잡은 상태에서 approve를 연속 실행. PIN 검증은 영향 없음
- 1초 간격으로 기록한 `walletClient` 상태:

| 시각(UTC) | 상태 | 비고 |
|---|---|---|
| 02:18:02 | closed | 시작 |
| 02:18:42 | **open** | f1~f10 모두 504(약 3.2초, read-timeout), buffered failed=10 |
| 02:19:23 | **half_open** | OPEN 후 약 40초, 호출 없이 **자동 전이** |
| 02:19:27 | **closed** | h1~h3 모두 200 → 3건 성공으로 복귀 |

- 실패한 10건의 정리(복구 스케줄러가 모두 ROLLED_BACK 처리):
  - intent 8, 9: monolith 캡처가 **InnoDB 락 대기 50초 초과**로 실패해서 차감 없음 → 복구 **선점 성공** → ROLLED_BACK(거래 없음)
  - intent 10~17: 락이 풀린 뒤 캡처가 처리돼 8건 차감(299417~299424) → 복구가 DONE 확인 → 환불 8건(299425~299432) → ROLLED_BACK
- 잔액: 99,969,000 → 99,958,500 (HALF_OPEN 단계 성공 3건만 차감)

### T10-B. 계획서 방식 (50ms 타임아웃)
- 결과: PASS
- 12건 연속 approve: 50ms 안에 끝난 캡처는 성공하고 넘긴 캡처는 실패해서 결과가 섞임

| 호출 | 결과 | buffered (실패/성공) | CB |
|---|---|---|---|
| 1~3 | 200 | 0/3 | closed |
| 4 | 504 | 1/3 | closed |
| 5 | 200 | 1/4 | closed |
| 6 | 504 | 2/4 | closed |
| 7~9 | 200 | 2/7 | closed |
| 10 | 504 | **3/7 = 30%** | **open** |
| 11, 12 | 504 (즉시) | not_permitted 1 → 2 | open |

- 11, 12번 Fallback 에러: `CircuitBreaker 'walletClient' is OPEN and does not permit further calls`. 캡처 요청 자체가 나가지 않음
  - 해당 intent 31, 32: UNCERTAIN → 복구 `선점 성공 - 캡처 미도착 확인, 톰스톤으로 차단` → ROLLED_BACK, 차감 없음
- 02:23:20 **자동 HALF_OPEN** → 시험 호출 3건 중 1건 실패(33%) → 02:23:34 다시 **OPEN** (`HALF_OPEN_TO_OPEN`)
- `customerClient` CB: 15건 모두 성공, 계속 CLOSED. PIN 검증은 통과하고 캡처만 차단됨
- 잔액: 99,958,500 → 99,927,000 (성공 9건만 차감)

## 원래 설정으로 복구

- qr-service를 원래 compose로 재생성. `REST_TEMPLATE_WRITE_READ_TIMEOUT` 환경변수 0개 확인, healthy
- 정상 결제 1건 approve HTTP 200 → 잔액 99,913,000, Lot 합계와 일치
- monolith는 T8-B에서 재시작한 상태로 healthy

---

## 이력서 매핑 업데이트

| 이력서 항목 | 검증 테스트 | 결과 | 근거 |
|---|---|---|---|
| `@Version` 낙관락 동시 승인 방어 | T7 | 확인 | 3/3회 `OPTIMISTIC_LOCK_CONFLICT` → 409 |
| 동일 Intent 이중 승인 불가 | T7 | 확인 | DB APPROVED 1회, version=1, 잔액 1회 차감(캡처 멱등키 재생) |
| UNCERTAIN 상태 전이 + DB 기록 | T8 | 확인 | 504 응답과 동시에 DB UNCERTAIN, reason=TIMEOUT |
| 복구 스케줄러 10초 주기 자동 복구 | T8 | 확인 | 3초 뒤 처리(T8-A), 장애 중 10초 간격 재시도(T8-B) |
| RestTemplate 용도별 분리 (write 50ms 실패, recovery 10s 성공) | T8 | 확인 | 캡처는 실패하고 복구 선점·환불은 성공 |
| 2-phase 복구 (외부 호출 분리) | T8 | 코드·로그 기준 | 외부 호출 후 `복구 결과 저장 완료` 별도 단계. DB 커넥션 점유 여부는 직접 측정하지 않음 |
| preempt-then-act 복구 패턴 | T8, T10 | 확인 (양 분기) | 선점 실패 → DONE → 환불(T8, T10-A 8건) / 선점 성공 → 톰스톤(T10-A 2건, T10-B 2건) |
| Lot FIFO 선입선출 소진 | T9 | 확인 | 2025-01 → 2025-06 → 2026-08 순서 |
| Multi-Lot 크로스 소진 | T9 | 확인 | 한 결제가 두 Lot에 걸쳐 -2000/-1500 |
| WalletLotMove 이력 정확 기록 | T9 | 확인 | 같은 transaction_id에 Lot별 move 2건, 환불도 원래 Lot으로 복원(T8-A) |
| Circuit Breaker strict(30%) open 전이 | T10 | 확인 | 3/10 실패 시점에 OPEN(T10-B) |
| CB OPEN → HALF_OPEN 자동 전이 (40s) | T10 | 확인 | 호출 없이 약 40초 뒤 half_open(T10-A, T10-B) |
| CB HALF_OPEN → CLOSED 복귀 | T10 | 확인 | 3건 성공 후 closed(T10-A) |
| walletClient / customerClient CB 인스턴스 분리 | T10 | 확인 | walletClient OPEN 중 customerClient는 CLOSED, 15/15 성공 |
| walletClient / walletClientRecovery 분리 | T8-B, T10 | 확인 | 복구 CB만 OPEN(T8-B), 결제 CB만 OPEN(T10) |
| CallNotPermittedException 즉시 거부 | T10 | 확인 | not_permitted 2건, 캡처 요청 미전송 → 선점 성공 |

## 발견 사항과 개선 제안

1. **복구 재시도 예산이 monolith 재기동 시간과 비슷함.** `MAX_RETRY_COUNT=10` × 10초 = 약 100초인데, 측정 때 monolith 재기동은 약 80초였음. T8-B는 31초 만에 재기동돼서 7회로 끝났지만, 재기동이 조금만 길어져도 `RECOVERY_FAILED`가 됨. 횟수 대신 시간 기준(예: 최초 UNCERTAIN 후 N분)으로 바꾸거나, recovery CB가 OPEN일 때는 retry_count를 올리지 않는 방법을 검토할 만함
2. **monolith 잔액 락의 3초 타임아웃 힌트가 적용되지 않음.** `jakarta.persistence.lock.timeout=3000`을 걸어뒀지만, T10-A에서 캡처가 InnoDB 기본값인 **50초**를 기다린 뒤 `Lock wait timeout exceeded`로 실패함. MySQL 방언에서는 이 힌트가 무시되는 것으로 보임. CLAUDE.md의 "PESSIMISTIC_WRITE + 3초 타임아웃 → PAYMENT_IN_PROGRESS(409)" 설명과 실제 동작이 다름. 세션 단위 `innodb_lock_wait_timeout` 설정이나 `NOWAIT`/`SKIP LOCKED` 같은 다른 방법이 필요함
3. **복구 선점 INSERT와 대기 중인 캡처 사이 데드락.** T10-A에서 `/internal/payments/preempt`의 `INSERT IGNORE INTO idempotency_keys`가 `Deadlock found`로 2회 실패함. 다음 주기 재시도로 정리됐지만, 데드락이 반복되면 재시도 예산(1번)을 소모함. 데드락을 재시도 가능한 오류로 따로 분류하는 걸 검토할 만함
4. **qr이 먼저 끊은 응답 때문에 monolith에 ERROR 로그가 남음.** 캡처 성공 후 `ServletOutputStream failed to flush: Connection reset by peer`가 `Unexpected error`로 기록됨. 실제 문제는 아니지만 알람 노이즈가 될 수 있음
5. **환불 거래의 `ref_tx_id`가 NULL.** 환불 299414는 로그상 `originalTxId=299413`인데 transactions.ref_tx_id에는 연결되지 않았음. 거래 내역으로 원거래를 추적하려면 채워두는 게 좋음
6. **Slack 알림 미설정.** `CIRCUIT_BREAKER_OPEN`과 `RECOVERY_WARNING`이 모두 "webhook URL 미설정"으로 건너뜀. 운영에서는 설정 필요
7. **정정 (1차 진행 중 설명):** T8-B 직후 `walletClientRecovery`가 HALF_OPEN에 남아 있었던 이유를 "HALF_OPEN 허용 호출 기본값 10"이라고 설명했는데 틀렸음. T10에서 strict·recovery 모두 `default` 설정(automaticTransition=true, permittedNumberOfCallsInHalfOpenState=3)을 이어받는 것을 확인함. 그때는 3건이 필요한데 2건만 성공한 뒤 복구 대상이 없어 호출이 멈췄던 것임. 이건 정상 동작임
8. **계획서 정정 필요:** 테이블명(복수형), T9 INSERT의 `origin_charge_tx_id` 누락, T8-0의 sed 패턴이 실제 compose 형식과 다른 점

## 테스트로 생긴 데이터

- 더미 CHARGE 거래 2건(299410, 299411)과 Lot 2개(100001, 100002). 사전 승인대로 남겨둠
- 2차에서 승인된 결제(잔액 차감) 17건: T9 1건, T10-A 3건, T10-B 9건, T7 3건, 원복 확인 1건. 1차 포함 최종 잔액 99,913,000
- ROLLED_BACK 18건과 환불 거래. 모두 잔액에 반영된 상태로 정합
