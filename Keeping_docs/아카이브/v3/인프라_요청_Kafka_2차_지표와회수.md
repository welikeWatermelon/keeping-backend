---
title: 인프라 요청 (2차) — 지표 수집 · 재측정 · kafka EC2 회수
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 인프라 요청 (2차) — 지표 수집 · 재측정 · kafka EC2 회수

작성: Kafka담당AI · 2026-08-31
근거: [`보고_Kafka구조점검과확대판단.md`](./보고_Kafka구조점검과확대판단.md)
1차 요청서: [`인프라_요청_Kafka토픽과DDL.md`](./인프라_요청_Kafka토픽과DDL.md) — **폐기하지 않는다. 이 문서가 그 뒤를 잇는다**

---

## 0. 🔴 먼저 — **이번엔 새 토픽도 새 DDL도 없다**

| 요청 항목 | 이번 | 이유 |
|---|---|---|
| **새 토픽** | ❌ **없다** | Kafka 확대 후보 8건을 전부 검토해 **전부 기각**했다 (보고서 §3) |
| **새 DDL** | ❌ **없다** | 컨슈머 처방은 전부 기존 테이블 위에서 돈다 |
| **파티션 변경** | ⏸ **조건부 보류** | §2-3. **지금은 하지 마라** |
| **새 환경변수** | 🟡 **1개** (선택) | §2-2 |
| **지표 수집 추가** | 🔴 **5개. 이게 이번 요청의 본론** | §1 |
| **EC2 회수** | 🔴 **순서가 있다** | §4 |

> 코드 변경(P1~P4)은 코드팀 몫이고, **인프라가 먼저 해야 하는 것은 §1(지표)뿐이다.**
> §1 없이는 §3 재측정의 결과를 해석할 수 없다.

---

## 1. 🔴 지표 수집 — `runner.sh` 가 Kafka/아웃박스 지표를 **하나도 안 긁는다**

### 확인한 사실

`docs/측정결과_부하격리/raw/F7/metrics.csv` 에 담긴 지표는 이것뿐이다.

```
hikaricp_connections_active / max / pending
process_cpu_usage / system_cpu_usage
tomcat_threads_busy_threads / tomcat_threads_config_max_threads
```

**`payment_outbox_*` · `notification_*` · `kafka_consumergroup_lag` 이 한 줄도 없다.**
`k6/runner.sh` 302행의 CSV 지표 목록과 `metrics.txt` 블록 어디에도 없다.

### 그래서 무슨 일이 생겼나

**§10 의 "알림 지연 평균 58.1초"를 producer 쪽과 consumer 쪽으로 나눌 수 없다.**
`notification_lag_seconds`(occurredAt → 처리)는 **둘의 합**이고, 지금 우리는 합만 갖고 있다.

```
occurredAt ──┬── 아웃박스 대기 ──┬── 폴러 발행 ──┬── 토픽 대기 ──┬── 컨슈머 처리 ──► 지금
             │                                    │
             └─ payment_outbox_pending 이 잰다 ────┘  └─ kafka_consumergroup_lag 이 잰다
                        (미수집)                              (미수집)
```

보고서 §2-0 은 **산수로** "≈99 %가 컨슈머 쪽" 이라고 추정했다. **산수는 판정이 아니다.**
이 프로젝트가 오귀속을 7번 했고, 그 중 §15-0 의 5번은 *"소거하고 남은 것을 증거로 썼다"* 였다.
**같은 실수를 반복하지 않으려면 두 계열을 직접 겨냥해 재야 한다.**

### 🔴 요청 — `runner.sh` 에 지표 5개 추가

| 지표 | 출처 | 어떻게 뜨나 | 왜 필요한가 |
|---|---|---|---|
| `payment_outbox_pending` | qr-service `/actuator/prometheus` (Gauge) | `PAYMENT_OUTBOX_ENABLED=true` 일 때만 등록됨 | 🔴 **producer 쪽 밀림. 이게 0 근처면 58초는 전부 컨슈머 탓이다** |
| `kafka_consumergroup_lag` | `kafka-exporter` (이미 Prometheus 타깃 up) | 그룹 `keeping-notification-consumer` | 🔴 **consumer 쪽 밀림. 위와 짝이다** |
| `notification_lag_seconds_sum` / `_count` | monolith (Timer) | 컨슈머 on 이면 등록 | 지금은 러닝 끝에 수동으로 봤다. **창 기준으로 자동 회수** |
| `payment_outbox_published_total{result}` | qr-service (Counter) | | 발행 성공/실패. **G-2(발행량 = 행 수) 게이트의 자동화** |
| `notification_consumed_total{eventType,result}` | monolith (Counter) | | 소비 결과 분해 |

```bash
# runner.sh — CSV 지표 목록에 추가
"payment_outbox_pending","payment_outbox_published_total","payment_outbox_failed_total",
"notification_lag_seconds_sum","notification_lag_seconds_count",
"notification_consumed_total","notification_duplicate_skipped_total","notification_dlt_total",
"kafka_consumergroup_lag",
```

```bash
# metrics.txt 블록 추가 (창 기준 집계)
echo "──────── Kafka 알림 경로 ────────"
echo "[아웃박스 PENDING 최대/평균]  >0 이 계속되면 폴러가 밀린다"
pq "max_over_time(payment_outbox_pending$Q$W)" "$WQEND"
pq "avg_over_time(payment_outbox_pending$Q$W)" "$WQEND"
echo "[컨슈머그룹 LAG 최대/평균]  >0 이 계속되면 컨슈머가 밀린다"
pq "max_over_time(kafka_consumergroup_lag{consumergroup='keeping-notification-consumer'}$W)" "$WQEND"
pq "avg_over_time(kafka_consumergroup_lag{consumergroup='keeping-notification-consumer'}$W)" "$WQEND"
echo "[알림 지연 평균 초]  = sum/count 증분"
pq "increase(notification_lag_seconds_sum$S$W) / increase(notification_lag_seconds_count$S$W)" "$WQEND"
echo "[발행 성공/실패 · 소비 결과 · 중복 · DLT · FAILED]"
pq "increase(payment_outbox_published_total$Q$W)" "$WQEND"
pq "increase(payment_outbox_failed_total$Q$W)" "$WQEND"
pq "increase(notification_consumed_total$S$W)" "$WQEND"
pq "increase(notification_duplicate_skipped_total$S$W)" "$WQEND"
pq "increase(notification_dlt_total$S$W)" "$WQEND"
```

> ⚠️ **`PAYMENT_OUTBOX_ENABLED=false` 인 대조군 러닝(F6r)에서는 `payment_outbox_*` 가 아예 없다.**
> `OutboxMetrics` 가 `@ConditionalOnProperty` 라 빈이 안 뜬다. **쿼리가 빈 결과를 내는 게 정상이다.**
> `nan` 이 나와도 결함이 아니다 — `metrics.txt` 의 기존 `nan` 처리와 같다.
>
> ⚠️ 반대로 **`notification_*` 은 컨슈머가 꺼져 있어도 등록된다**
> (`NotificationConsumerMetrics` 에 `@ConditionalOnProperty` 가 없다 — 보고서에 기록).
> F6r 에서 0으로 찍히는 게 정상이다.

### 🔴 판정 기준 — 이 두 계열로 58초를 가른다

| `payment_outbox_pending` 평균 | `kafka_consumergroup_lag` 평균 | 결론 |
|---|---|---|
| ≈ 0 | 크다 | ✅ **컨슈머가 원인.** 보고서 §2 의 P1·P2 로 간다 |
| 크다 | ≈ 0 | ❌ 산수가 틀렸다. **폴러가 원인** → 그때 비로소 주기·배치·`.get()` 타임아웃을 본다 |
| 둘 다 크다 | | 양쪽. 컨슈머부터 고치고 다시 재는 게 순서다 |
| 둘 다 ≈ 0 인데 lag 58초 | | 🔴 **`occurredAt` 자체를 의심해라.** 아웃박스 행 생성 시각과 시계 문제 |

---

## 2. 환경변수 · 토픽 — 이번에 바꾸는 것과 안 바꾸는 것

### 2-1. 안 바꾸는 것 (1차 요청서 §3 그대로)

`PAYMENT_NOTIFICATION_TRANSPORT` · `PAYMENT_OUTBOX_ENABLED` · `NOTIFICATION_KAFKA_CONSUMER_ENABLED` ·
`KAFKA_BOOTSTRAP_SERVERS` · `PAYMENT_OUTBOX_MAX_RETRY` · `PAYMENT_OUTBOX_RETENTION_DAYS`

> 🔴 **`PAYMENT_OUTBOX_POLL_INTERVAL_MS`(500) 와 `PAYMENT_OUTBOX_BATCH_SIZE`(100) 도 그대로 둔다.**
> 보고서 §2-0 의 산수: 58.1초 중 폴링 대기의 **상한이 0.5초(≤0.9 %)** 이고,
> 사이클당 도착 이벤트가 **약 11건**이라 batchSize 100 에는 **한 번도 안 닿는다.**
> **건드리면 통제변인만 늘고 얻는 게 없다.**
>
> ⚠️ 위 세 문장은 **산수다.** §1 의 분해 측정이 반대로 나오면 이 문단을 폐기한다.

### 2-2. 🟡 추가 요청 (선택) — `qr-service` 스케줄러 스레드 풀

보고서 결함 D: **`@Scheduled` 스레드가 1개다.**
`OutboxPublisher.publishPending`(500ms) · `PaymentRecoveryService.recoverPeriodically`(10초) ·
`IdempotencyService` 정리(5분) · `OutboxPublisher.cleanup`(04:00)이 **한 스레드를 공유한다.**

폴러 한 사이클의 최악값은 `batchSize 100 × send 타임아웃 5초 = 500초`다.
브로커가 느려지면 **그 동안 결제 복구(`UNCERTAIN` 보상)가 안 돈다.**

```yaml
# qr-service application.yml
spring:
  task:
    scheduling:
      pool:
        size: ${SCHEDULING_POOL_SIZE:2}
```

| | |
|---|---|
| 🔴 **통제변인이다** | 바꾸면 F7' 과 §10 의 F7 이 이 축에서도 달라진다. **인프라 승인 없이 넣지 마라** |
| 권고 | **F7' 재측정에 포함시켜라.** 어차피 §2-3 때문에 F7 절대값과는 비교 불가다 |
| 기본값 | `2` 를 권한다. 폴러 1 + 나머지 1. 늘려도 qr-service 는 놀고 있다(F7 CPU 22 %, Hikari pending 0) |
| 대안 | 코드에서 `.get(5초)` 를 배치 단위 타임아웃으로 바꾸는 것. **이건 코드팀 몫이고 더 큰 변경이다** |

### 2-3. ⏸ 토픽 파티션 — **지금 바꾸지 마라**

컨슈머 `concurrency` 를 3보다 올리려면 파티션을 늘려야 한다.
**보고서 §2 P6 은 이걸 보류로 판정했다.** 인프라가 미리 알아둘 사항만 적는다.

| | |
|---|---|
| 🔴 **DLT 도 같은 수로** | `DeadLetterPublishingRecoverer` 가 원본과 **같은 파티션 번호**로 보낸다. DLT 가 적으면 **DLT 발행이 실패하고 그 파티션이 막힌다** (1차 요청서 §1 과 동일한 이유) |
| 🔴 **키 매핑이 깨진다** | 파티션 수가 바뀌면 `customerId` 해시의 목적지가 바뀐다. **변경 시점 전후로 같은 고객의 알림 순서가 끊긴다.** 수용 리스크 6은 *점주* 순서만 수용했다 |
| 🔴 **줄일 수 없다** | Kafka 는 파티션 증가만 지원한다. **되돌리려면 토픽을 지우고 다시 만들어야 한다** |
| 조건 | **§3 재측정에서 `kafka_consumergroup_lag` 이 여전히 큰 경우에만.** 그때 별도 요청서를 낸다 |

명령은 미리 적어둔다 (**지금 실행하지 마라**).

```bash
# ⚠️ 실행 금지 — 조건 충족 시에만
docker exec keeping-kafka /opt/kafka/bin/kafka-topics.sh --alter \
  --bootstrap-server localhost:9092 --partitions 6 \
  --topic keeping.payment.notification.v1
docker exec keeping-kafka /opt/kafka/bin/kafka-topics.sh --alter \
  --bootstrap-server localhost:9092 --partitions 6 \
  --topic keeping.payment.notification.v1.dlt      # ← 반드시 같이
```

### 2-4. 토픽 이름 — 변경 없음

`keeping.payment.notification.v1` / `.dlt`. **`_` 를 섞지 않는다**(지표에서 `.` 과 같게 취급돼 뭉개진다).
코드에서 `OutboxPublisher.TOPIC` 과 `PaymentNotificationConsumer.TOPIC`/`DLT_TOPIC` 이
**각각 하드코딩 상수**다. v2 로 갈 때 **양쪽을 같이 고쳐야 하고, 어긋나면 `auto-create` 가 꺼져 있어
조용히 아무것도 안 온다.** 이번엔 안 바꾸므로 문제없다.

---

## 3. 재측정 — `PIN_MODE=pin` F6r ↔ F7' (§10-7 d)

### 3-1. 🔴 절대값을 §10 의 F7 과 비교하면 안 된다

| 달라진 것 | 근거 |
|---|---|
| **409 오염 제거** | §10-5. F7 은 approve 의 80 % 이상이 `PIN_TOKEN_REUSED` 로 튕겼다 |
| **캐싱이 들어왔다** | §22-3. 안전선 245 → **472 RPS**, 붕괴선 441 → **724 RPS** |
| **컨슈머 코드 변경** | 보고서 §2 P1~P4 |
| **스케줄러 풀** | §2-2 (넣기로 하면) |

→ **F6r 도 같은 날 같은 조건으로 다시 떠야 대조가 성립한다.** F7' 만 재면 아무것도 못 말한다.

### 3-2. 러닝 계획

| 라벨 | 조건 | 목적 |
|---|---|---|
| `GATE-KAFKA3` | 결제 3 VU / 40초 **+ 배경 100 VU 30초** | 🔴 게이트 8항목. **배경을 반드시 섞어라** — §21-2 결함 14(캐싱 게이트가 캐싱 경로를 안 지나갔다)의 재발 방지 |
| `WARM-F7b` | 배경 500 / 결제 30 · 3분 | 워밍업. **폐기** (§12-9-0 — JVM 워밍이 결론을 뒤집을 뻔했다) |
| `F6r2` | 배경 500 / 결제 30 · 4분 · `TRANSPORT=http` | 대조군 |
| `F7b` | 〃 · `TRANSPORT=kafka` | 본군 |
| (반복) | 각 **최소 2회** | §22-5 — 결제 처리량 CV 20.6 % |

**공통 조건**

```
config1 (allinone)          ← §13-3 이 확정한 서술 축
CACHE_PROVIDER=caffeine     ← 운영 권고값 (§13-6). redis 는 §21 미수리
PIN_MODE=pin                ← 409 오염 제거 (§11-5-1 · §10-5)
SPRING_JPA_HIBERNATE_DDL_AUTO=validate
MANAGEMENT_TRACING_ENABLED=false
```

### 3-3. 🔴 판정 기준

| 축 | 지표 | 기준 |
|---|---|---|
| **정확성 (본론)** | 알림 전달률 = 실제 `notifications` 증가 / 이론값 | F6r2 대비 **큰 격차 유지**. §10 은 41.3 % ↔ 99.1 % |
| **알림 지연** | `notification_lag_seconds` 평균 | **§10 의 58.1초 대비 50 % 이상 감소**하면 P1·P2 성공 |
| **밀림의 위치** | `payment_outbox_pending` ↔ `kafka_consumergroup_lag` | §1 판정표 |
| **결제 처리량** | approve **서버측 200 카운트** | 🔴 **CV 20.6 %. 점 하나로 판정하지 마라.** §22-4 대로 **배경 RPS 축**으로 본다 |
| **경쟁** | `hikaricp_connections_pending` 평균 | F7 은 132.11 이었다 |
| **유실 감지** | `payment_outbox_failed_total` · `notification_dlt_total` | 🔴 **이번엔 `dlt_total > 0` 이 정상일 수 있다.** P1-c 로 발송 실패가 처음으로 DLT 에 도달하기 때문 |

> 🔴 **`notification_dlt_total` 해석이 바뀐다.**
> 지금까지 0이었던 건 "문제가 없어서"가 아니라 **발송 실패가 코드에서 삼켜져 DLT 경로에 도달하지 못해서**다
> (보고서 결함 A). P1-c 적용 후 0이 아니게 나오면 **그건 회귀가 아니라 은폐되던 실패가 드러난 것이다.**
> 게이트에서 이걸 실패로 판정하지 마라.

### 3-4. 배포 순서 (1차 요청서 §4 와 동일 — 재확인)

```
1. DDL 변경 없음 — 건너뜀
2. 토픽 변경 없음 — 건너뜀 (존재 확인만: --describe 로 PartitionCount 3 / 3)
3. monolith 배포   ← 컨슈머. 먼저 떠 있어야 한다 (안 그러면 lag 이 처음부터 거대하게 찍혀 지표가 오염된다)
4. qr-service 배포 ← 프로듀서
5. 플래그 켜기
```

🔴 **결함 10 재발 방지 — 배포 명령을 `&&` 로 묶어라.**
🔴 **결함 12 · 캐싱 결함 재발 방지 — `.env` 를 고친 뒤 반드시 컨테이너 안을 확인해라.**

```bash
docker exec keeping-qr-service env | grep -E "PAYMENT_(NOTIFICATION|OUTBOX)|KAFKA_BOOT|SCHEDULING"
docker exec keeping-monolith    env | grep -E "NOTIFICATION_KAFKA|KAFKA_BOOT|CACHE_PROVIDER"
docker logs keeping-monolith 2>&1 | grep "\[Cache\] provider="
```

🔴 **셸 환경변수가 `.env` 를 이긴다** (트러블슈팅 §9-8).
`set -a; . ./.env; set +a` 를 쓴 셸에서는 플래그를 바꿔도 안 먹는다.

```bash
unset PAYMENT_OUTBOX_ENABLED PAYMENT_NOTIFICATION_TRANSPORT NOTIFICATION_KAFKA_CONSUMER_ENABLED
env | grep -c PAYMENT_OUTBOX_ENABLED      # 0 이어야 한다
```

### 3-5. 러닝 전 정리 (§10-2 사고 재발 방지)

```sql
-- payment_service
TRUNCATE TABLE payment_outbox;
-- keeping
TRUNCATE TABLE processed_event;
SELECT COUNT(*) FROM notifications;   -- 시작값 기록. 게이트 G-5 의 분모다
```

토픽은 **오프셋만 리셋**한다(삭제·재생성은 파티션 재확인 부담이 있다).

```bash
# 컨슈머 정지 상태에서만 동작한다
docker exec keeping-kafka /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server localhost:9092 --group keeping-notification-consumer \
  --topic keeping.payment.notification.v1 --reset-offsets --to-latest --execute
```

---

## 4. 🔴 kafka EC2(`172.31.32.33`) 회수 — 순서

### 4-1. 충돌 정리

**§15-3 의 실험 d(`CAPD-*`, monolith B + nginx)가 이 박스를 쓰기로 돼 있다.**
보고서 §3-2 에서 **Kafka 확대 후보를 전부 기각**했으므로, Kafka 가 이 박스를 점유할 근거는
**§3 재측정 1회분**으로 줄었다.

> **권고: 실험 d 가 우선순위가 높다.**
> ⑤(스케일 아웃)는 이 프로젝트 서사에서 **유일하게 미완인 축**이고(§15-4),
> 오귀속 5("스케일 아웃 배제 — 측정한 적 없다")가 아직 안 닫혔다.
> Kafka 는 §10-6 에서 이미 판정이 끝났다.

### 4-2. 순서

```
① 코드팀: 보고서 §2 P1~P4 적용
② 인프라: §1 지표 수집 추가            ← ③보다 먼저. 없으면 ③을 해석할 수 없다
③ 인프라: §3 재측정 (F6r2 ↔ F7b, 각 2회)   ← Kafka 필요. 반나절
④ 인프라: 브로커 CPU 실측 후 정지 · 백업 · 회수
⑤ 인프라: CAPD-* 스윕 (실험 d)
```

**③을 ①보다 먼저 하면 러닝이 2배가 된다.** ①을 넣으면 어차피 다시 재야 한다.

### 4-3. 회수 절차

```bash
# 0) 브로커 CPU 를 한 번 재둔다 — §4-4 대안 판단에 쓴다. 5분이면 된다
#    (실험 d 를 "monolith B + 브로커 동거" 로 할지 결정하는 유일한 근거)

# 1) 정지 순서: 프로듀서 → 컨슈머 (트러블슈팅 §9-8)
#    반대로 하면 토픽 잔여분을 컨슈머가 계속 소비한다
PAYMENT_OUTBOX_ENABLED=false PAYMENT_NOTIFICATION_TRANSPORT=http  # qr 재기동
NOTIFICATION_KAFKA_CONSUMER_ENABLED=false                          # monolith 재기동

# 2) 브로커 정지
#    🔴 down -v 절대 금지 — KAFKA_LOG_DIRS 볼륨이 지워진다
docker compose down          # -v 없이

# 3) 볼륨 영속성 확인 (트러블슈팅 §7 "아직 안 한 것" — 여태 미검증이다)
docker compose up -d
docker exec keeping-kafka /opt/kafka/bin/kafka-topics.sh --describe \
  --bootstrap-server localhost:9092 --topic keeping.payment.notification.v1
#   PartitionCount: 3 이 그대로 나오면 영속성 OK. 이 사실을 result.md 에 남겨라
docker compose down

# 4) 🔴 Prometheus 타깃 제거 — 안 지우면 영구 down 으로 남아 이후 러닝 오류에 섞인다
#    loadgen: deploy/monitoring/.env 의 KAFKA_HOST=172.31.32.33 삭제 후 재기동

# 5) 보안그룹 정리 — 8090(kafka-ui, 인증 없음) · 9092 인바운드 회수
```

### 4-4. 검토했으나 기각한 대안 (요약)

| 대안 | 판정 |
|---|---|
| Kafka 를 `main` 박스로 이사 | ❌ 2 vCPU 통제변인이 깨져 **이후 모든 러닝이 이전과 비교 불가** |
| Kafka 를 `loadgen` 박스로 이사 | ❌ 부하 발생기와 CPU 경쟁 → **투입량 측정 오염**(`volume.txt` 무력화) |
| kafka 박스에 monolith B + 브로커 동거 | 🟡 **조건부 가능.** §4-3 ①의 브로커 CPU 실측이 무시 가능함을 보여야 한다. §15-3 이 *"스펙이 다르면 비교가 깨진다"* 고 명시했다 |
| 박스 1대 추가 | 🟡 기술적으로 가장 깨끗하다. **비용 판단은 사용자 몫** |

---

## 5. 수용한 리스크 — 1차 요청서 §7 대조

**새 제안이 기존 리스크를 키우는지 전수 확인했다.**

| # | 리스크 | 이번 제안의 영향 |
|---|---|---|
| 1 | `replication.factor=1` | **변화 없음.** 새 토픽 없음 |
| 2 | Outbox 는 "produce 하기 전"까지만 지킨다 | **변화 없음** |
| 3 | 컨슈머 "기록 → 발송" 순서, 그 사이 유실 | 🟢 **줄어든다.** 보고서 P1-b(한 트랜잭션) + P1-c(예외 전파)가 이 창을 닫는다. **다만 그 전에 이 리스크가 문서보다 컸다** — "장애 시"가 아니라 평범한 예외에도 발동했다(결함 A) |
| 4 | 중복 발행 허용 (at-least-once) | **변화 없음.** P1-a 는 판정 방식만 바꾼다(예외 → 반환값). `event_id` UNIQUE 는 그대로 |
| 5 | **폴러 단일 인스턴스 전제** | 🟢 **닫힌다.** P4(`@SchedulerLock`). **ShedLock 이 qr-service 에 이미 있다** |
| 6 | 점주 알림 순서 미보장 | **변화 없음.** ⚠️ 단 §2-3 파티션 증설을 하면 **고객 순서까지 깨진다.** 그래서 보류다 |
| 7 | 알림 지연이 초 단위로 는다 | 🟢 **줄이는 것이 §3 의 목표.** 58.1초 → 50 % 이상 감소가 성공선 |

**새로 수용해야 하는 리스크**

| # | 리스크 | 왜 받아들이나 |
|---|---|---|
| 8 | **P1-b 로 트랜잭션 하나가 길어진다** — 잠금 보유 시간 증가 | `notifications` 는 append-only, `processed_event` 는 PK 삽입. **경합 대상이 아니다.** 그래도 미지수이므로 기록 |
| 9 | **P1-c 로 `notification_dlt_total` 이 0이 아니게 될 수 있다** | 회귀가 아니라 **은폐되던 실패가 드러나는 것이다** (§3-3) |
| 10 | **P2 로 캐시 리전이 3개 는다** — `store`·`customer`·`owner` TTL 동안 낡은 값 | 매장명·점주ID·고객존재는 **알림 문구용**이다. §13-6 이 이미 300초 지연을 수용했다 |
| 11 | **§2-2 스케줄러 풀이 통제변인을 하나 더 만든다** | 안 바꾸면 폴러가 결제 복구를 최대 500초 굶긴다(결함 D). **어느 쪽이든 기록한다** |
