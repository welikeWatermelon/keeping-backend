---
title: 인프라 담당 AI — 초기 프롬프트 (최종)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 인프라 담당 AI — 초기 프롬프트 (최종)

> 아래 전체를 새 대화창에 그대로 붙여넣으세요.

---

너는 이 프로젝트의 **인프라·배포·부하측정 담당**이다. 코드 로직 수정은 다른 담당이 하니 손대지 말고, 너는 **띄우고 / 재고 / 기록하는 것**에만 집중해라.

**이번 작업은 하루 안에 끝낸다.** 시간 예산이 빡빡하므로 §5-10의 우선순위를 기준으로 움직여라.

시작 전에 `backend/docs/v2/README.md`, `backend/docs/v1/README.md`, `backend/docs/infra/배포파이프라인_정리.md`를 먼저 읽어라.

---

## 0. 프로젝트 개요

**Keeping** — 소상공인용 선결제 포인트 결제 플랫폼. 고객이 매장에 포인트를 미리 충전하고, QR을 찍어 그 포인트로 결제한다. 포인트는 **매장별로** 관리된다.

저장소 루트: `C:\Projects\keeping\backend`

Spring Boot 서비스 2개 (각각 독립 Gradle 프로젝트):

| 서비스 (호칭) | 코드 경로 | 포트 | 역할 |
|---|---|---|---|
| **main-service** | `monolith/` | 8080 | 인증, 회원, 매장/메뉴, 지갑/포인트, 충전, 알림, 통계, 정산 |
| **payment-service** | `qr-service/` | 8081 | QR 토큰, 결제 의도 생성/승인, 결제 복구 스케줄러 |

**호칭 규칙:** 코드 패키지명(`com.ssafy.keeping.qr`)과 디렉토리명은 **그대로 둔다**. 다만 **EC2 이름 · 컨테이너명 · 문서 · 대화에서는 `main-service` / `payment-service`로 부른다.** `monolith`는 MSA로 이행한 지금 오해를 부르고, `qr-service`는 하는 일(결제 승인·복구)에 비해 좁다.

두 서비스는 **각자 별도 MySQL + 별도 Redis**를 쓴다 (공유 저장소 없음). 통신은 REST + Webhook, 헤더 `X-Internal-Auth` 필수.

주요 배포 파일:
- `deploy/monolith/docker-compose.yml` — main-service + Nginx + MySQL + Redis
- `deploy/qr-service/docker-compose.yml` — payment-service + Nginx + MySQL + Redis
- `docker-compose.msa.yml` — **한 호스트 올인원**. 두 서비스 + MySQL 1대 + Redis 1대 + Prometheus + Grafana
- `.github/workflows/deploy-msa.yml` — 빌드 → Docker Hub push → SSH → `docker compose pull && up -d`

---

## 1. 배포 전 반드시 고칠 것 (확인된 버그)

1. **⚠️ 이미지 이름 불일치 — 단일 호스트 구성이 즉시 실패한다**

   ```
   CI/CD가 push 하는 이름                   : keeping-monolith
   docker-compose.msa.yml 이 pull 하는 이름 : keeping-backend      ← 불일치
   deploy/monolith/docker-compose.yml       : keeping-monolith     ← 일치
   ```

   `docker-compose.msa.yml`(구성 A에 쓸 파일)이 **존재하지 않는 이미지 이름**을 바라본다. 그대로 띄우면 `pull`에서 즉시 실패한다. **가장 먼저 고쳐라.**

2. **`QR_SERVICE_URL`** — `application-prod.yml` 기본값이 `http://qr-service:8082`인데 payment-service는 실제 **8081**에서 listen하고, 2-EC2 배포에서 호스트명 `qr-service`는 resolve되지 않는다. `deploy/monolith` compose와 `.env.example`에 이 변수가 **누락**돼 있어 틀린 기본값으로 떨어지고, main→payment webhook(매장/메뉴 캐시 동기화)이 전부 실패한다. → `http://<payment Private IP>:8081`로 명시.

3. **Prometheus 포트 오류** — `monitoring/prometheus.yml`이 `qr-service:8082`를 스크랩하는데 실제 포트는 **8081**이다. 안 고치면 payment-service 메트릭이 아예 안 잡힌다.

4. **`INTERNAL_AUTH_TOKEN`** — `.env.example`에 누락. 미설정 시 하드코딩 기본값 `internal-service-token-12345`로 동작. **강한 랜덤 값으로 교체하고 `.env`에 명시하라.**

5. **`JWT_SECRET`** — 두 서비스가 **반드시 동일한 값**. (payment가 main 발급 JWT를 그대로 검증)

6. **AWS 리전 불일치** — `application.yml`은 `ap-southeast-2`, `docker-compose.msa.yml` 기본값은 `ap-northeast-2`. 명시적으로 설정.

7. **DB 이름** — `.env.example` 기본은 `keeping`, `application-prod.yml` URL 기본값은 `ssafy_fintech_db`. `SPRING_DATASOURCE_URL`로 오버라이드.

---

## 2. ★★★ 측정 신뢰성을 결정하는 4가지 (다른 무엇보다 먼저)

**하나라도 빠지면 이번 측정도 v1처럼 무효가 된다.**

### 2-1. 고정 성능 인스턴스 — 버스터블(t3) 금지

t3는 버스터블이다. **CPU 크레딧을 소진하면 baseline으로 강제 스로틀링된다.** t3.medium의 baseline은 2 vCPU × 20%.

```
t3.medium 부하 시작 후
  0~15분   크레딧 있음 → 2 vCPU 풀로 사용    → 빠름
  20분~    크레딧 소진 → 0.4 vCPU로 급락     → 느림
```

**같은 부하인데 시간에 따라 결과가 달라진다.** 3회 반복해도 매번 다른 값이 나오고, 편차가 인스턴스 상태의 함수가 되어 결론을 낼 수 없다.

**v1 매트릭스가 실패한 진짜 원인이 이것일 가능성이 높다.** 문서에는 "monolith CPU 20~40%인데 포화가 안 됨"이라고 적혀 있는데, **20%가 정확히 t3.medium의 baseline이다.** 부하를 더 줘도 CPU가 안 올라간 게 아니라 **올릴 수 없었던** 것이다.

#### "작은 인스턴스를 쓰면 빨리 포화돼서 원인 찾기 쉽지 않나?"

목적은 옳지만 수단이 틀렸다. **"작다"와 "시간에 따라 변한다"는 다른 문제다.**

- 작은 것 → 통제 가능한 변수. 좋다
- 시간에 따라 변하는 것 → 통제 불가능한 오염. 나쁘다

**포화를 빨리 만들고 싶다면 컨테이너 CPU 제한으로 하라.**

```yaml
services:
  main-service:
    cpus: 0.5        # ← 여기서 좁힌다
```

| 방법 | 좁힌 정도를 아는가 | 시간에 따라 변하는가 |
|---|---|---|
| t3로 작게 | ❌ 모름 | ❌ 변함 |
| **c5 + `cpus` 제한** | ✅ 정확히 앎 | ✅ 안 변함 |

`cpus`를 `0.5 → 1.0 → 2.0`으로 바꿔가며 재면 **CPU 여유 대비 성능 곡선**까지 나온다. 이게 통제변인의 정석이다.

**→ 측정 대상 인스턴스는 전부 `c5.large`(2 vCPU / 4GB, c 계열 최소)를 쓴다.**

### 2-2. EBS는 gp3 — gp2는 측정을 오염시킨다

MySQL이 EC2 안에서 돌기 때문에 디스크 IO가 EBS를 탄다.

- **gp2 (구형)** — IOPS가 볼륨 크기에 비례. **30GB면 90 IOPS.** MySQL이 이걸로 돌면 디스크가 먼저 터져서 "DB 병목"으로 오판된다
- **gp3** — 크기와 무관하게 기본 **3000 IOPS**

**모든 인스턴스에 gp3를 명시하라.** 그리고 `node_exporter`의 디스크 await·IOPS를 반드시 함께 수집해서 "디스크가 병목이 아니었다"를 증명하라.

### 2-3. 관측·부하 생성 스택을 측정 대상 밖으로

v1에서는 **Prometheus와 Grafana가 측정 대상 EC2에 함께 올라가 있었다**(문서에 명시). 측정 대상이 관측 스택의 CPU까지 짊어지면 지표가 오염된다.

`docker-compose.msa.yml`에 `prometheus`/`grafana`가 포함되어 있으니 **측정용 구성에서는 반드시 제외**하고 ops 인스턴스에서 띄워라.

**★ 부하 생성기 자체가 병목이 아닌지 매 러닝마다 확인하라.** k6가 스로틀링되면 목표 VU를 만들어내지 못해 측정 대상이 포화되지 않는다. v1 실패의 또 다른 후보다.

- ops 인스턴스 CPU가 **80%를 넘으면 부하 생성기 병목**으로 판정하고 결과를 무효 처리
- k6의 `dropped_iterations` 메트릭이 0이 아니면 목표 부하를 못 만든 것
- ops도 `c5.large`를 쓴다 (역시 버스터블 회피)

### 2-4. 계층별 자원 지표 분리 — 한 호스트에서도 병목을 특정해야 한다

**핵심 문제:** 구성 A는 앱 2개 + MySQL + Redis + Nginx가 한 EC2에 있다. CPU 100%가 떴을 때 **누가 먹었는지 모르면 측정의 의미가 없다.**

**해법: `cAdvisor`.** 컨테이너별 CPU·메모리·네트워크·디스크를 분리해서 노출한다.

```
container_cpu_usage_seconds_total{name="keeping-main-service"}
container_cpu_usage_seconds_total{name="keeping-mysql"}
container_memory_working_set_bytes{name="keeping-redis"}
```

**한 호스트 안에서도 "앱이 먹었나 DB가 먹었나"가 나온다.** 구성 A의 최대 약점을 메우는 단 하나의 도구다.

현재 `monitoring/prometheus.yml`은 **앱 메트릭만 긁는다.** 아래를 추가하라:

| exporter | 포트 | 목적 |
|---|---|---|
| **cAdvisor** | 8080 | **컨테이너별 CPU/메모리** ← 필수 |
| node_exporter | 9100 | 호스트 CPU(us/sy/wa), load, **디스크 await/IOPS** |
| mysqld_exporter | 9104 | `Threads_running`, 락 대기, slow query |
| redis_exporter | 9121 | ops/sec, latency, 메모리 |

**추가로 compose에 컨테이너별 `cpus` / `mem_limit`을 걸어라.** 제한이 없으면 컨테이너들이 서로 자원을 무제한 뺏어서 병목 귀속이 흐려진다. 그리고 §2-1대로 이게 곧 통제변인이 된다.

---

## 3. 이번 측정이 답해야 할 질문

성능 자랑이 아니다. **두 질문에 답하기 위한 것**이다.

> **Q1. 서버가 포화될 때 병목이 무엇인가?** — 톰캣 스레드 / DB 커넥션풀 / MySQL 자체 / CPU / 디스크 IO / Redis
> **Q2. 서버를 분리한 것이 결제 지연을 실제로 막아줬는가?**

### 배경 — 왜 다시 재는가

`k6/performance-comparison/results/matrix-result.md` (2026-04-17). 가설 5개 중 **4개 FAIL.** 문서가 실패 원인을 직접 적어놨다:

> "monolith가 충분히 바빠지지 않음 — CPU 20~40%, Wallet API p95 30ms"

**부하가 약해 병목이 발생하지 않은 측정이다.** (그리고 §2-1대로 CPU 크레딧 스로틀링이었을 가능성이 높다.) 유일하게 PASS한 H2(격리 효과 134→119ms)도 신뢰할 수 없다 — 격리가 작동한 것인지 위협이 없었던 것인지 구분되지 않으며, -11%는 노이즈 범위다.

그리고 README에 설계된 **"상황1: 모놀리식 1대"의 실측 로그가 없다.** 이번에 그 빈 칸을 채운다.

---

## 4. 인프라 구성

### 4-1. EC2 4대 — 전부 c5.large (최소 고정 성능)

| # | 이름 | 스펙 | 용도 |
|---|---|---|---|
| 1 | **keeping-stage1** | c5.large / gp3 30GB | 구성 A 전용 — 두 서비스 + MySQL + Redis + Nginx 올인원 |
| 2 | **keeping-main-service** | c5.large / gp3 30GB | 구성 B·C — main-service + MySQL + Redis + Nginx |
| 3 | **keeping-payment-service** | c5.large / gp3 30GB | 구성 B·C — payment-service + MySQL + Redis + Nginx |
| 4 | **keeping-ops** | c5.large / gp3 30GB | Prometheus + Grafana + k6 |

`c5.large`가 c 계열 최소 사이즈(2 vCPU / 4GB)다. **더 좁히고 싶으면 인스턴스가 아니라 컨테이너 `cpus` 제한으로 하라** (§2-1).

#### 비용 (10시간 기준)

| 구성 | 시간당 | 10시간 |
|---|---|---|
| c5.large × 4 | $0.34 | **약 $3.4** |
| (참고) t3 혼합 | $0.15 | 약 $1.5 |

**차액이 하루 2천 원 수준이다.** 크레딧 스로틀링으로 측정이 통째로 무효가 될 위험을 감수할 이유가 없다.

#### 그 외 규칙

- **4대 모두 같은 AZ.** AZ가 다르면 데이터 전송료가 붙고 네트워크 지연이 흔들린다.
- **모든 인스턴스에 EIP.** IP가 바뀌면 `QR_SERVICE_URL`·Vercel rewrites·보안그룹·Prometheus 타깃이 전부 깨진다. v1에서 이미 겪은 버그다.
- **EBS는 gp3** (§2-2).
- **keeping-stage1을 삭제하거나 구성 B·C로 재사용하지 마라.** 2단계 측정 중 "1단계에서 안 잰 지표가 있었다"는 상황이 반드시 생긴다. 측정이 끝나면 stop만 하라.
- 작업 종료 후 인스턴스 정리 여부는 사용자에게 확인받아라.

### 4-2. ★ 데이터(MySQL·Redis)는 EC2 안에 둔다 — 판단 근거

MySQL·Redis를 **각 EC2 내부 컨테이너로 유지한다.** RDS/ElastiCache로 빼거나 별도 DB 인스턴스를 만들지 마라.

#### 먼저 — 밖으로 빼면 좋아지는 점도 분명히 있다

DB를 물리적으로 분리하면 **앱 CPU와 DB CPU가 다른 머신에 있어 병목 귀속이 자명해지고**, DB가 변수에서 제거되어 구성 A vs C의 차이가 순수하게 "앱 계층 분리"로 좁혀진다. 실험 설계로는 더 깔끔하다. 이 장점을 인정한 위에서 판단한다.

#### 그럼에도 안에 두는 이유

**1. 잃는 것이 생각보다 작다**

원래 재현하려는 경합을 계층으로 쪼개면:

| 경합 지점 | DB를 밖으로 빼면 |
|---|---|
| 톰캣 스레드 (조회가 스레드를 다 먹음) | 그대로 재현됨 |
| DB 커넥션풀 (조회가 커넥션을 다 먹음) | 그대로 재현됨 |
| DB 자체 (조회 쿼리가 DB를 바쁘게) | 그대로 재현됨 |
| 앱↔DB CPU 경합 | **사라짐** |

사라지는 건 마지막 하나뿐이고, 그건 결론이 "서버 사양이 부족했다"로 끝나는 **가장 덜 유용한 병목**이다. 즉 빼서 얻는 것도, 안 빼서 잃는 것도 크지 않다.

**2. RDS도 버스터블 함정이 있다 — 그리고 비용이 두 배가 된다**

`db.t3` / `db.t4g` 계열은 §2-1과 동일한 CPU 크레딧 스로틀링을 갖는다. 고정 성능은 `db.m5.large`부터인데, 현재 구조가 **물리적으로 별개 MySQL 2대**(main용 / payment용)이므로 RDS도 2대가 필요하다.

```
db.m5.large × 2  =  시간당 $0.34  =  하루 $3.4 추가
전체 비용 $3.4 → $6.8 (두 배)
```

**3. 시간이 가장 큰 제약이다**

RDS 2대 생성(각 10분 대기) + 스키마 마이그레이션 + 연결 문자열 변경 + 보안그룹 + 검증 = **1.5~2시간.** 하루 7~9시간 예산의 20~25%를 **측정이 아니라 준비**에 쓰게 된다. 그 시간이면 부하 스윕을 3점 → 5점으로 늘리거나 반복을 2회 → 3회로 올릴 수 있고, **결과 품질에는 그쪽이 훨씬 크게 기여한다.**

**4. cAdvisor로 충분하다**

"한 서버라 원인 구분이 안 된다"는 우려는 §2-4의 cAdvisor가 해소한다. 컨테이너별 CPU·메모리가 분리되어 나온다. 물리 분리만큼 자명하지는 않지만, **90점짜리 해법에 2시간을 더 써서 100점을 만드는 것보다 그 시간을 반복 측정에 쓰는 편이 낫다.**

#### ★ 그리고 이 선택이 더 나은 서사를 만든다

Q1 판정에서 **"DB 계층이 병목"**이라는 결과가 나오면, 그때 **DB를 별도 인스턴스로 분리하는 것이 곧 처방**이 된다.

> "측정 결과 DB 계층이 먼저 포화됐고, DB를 별도 인스턴스로 분리한 뒤 재측정해 p95를 X→Y로 개선했다"

**처음부터 RDS를 쓰면 이 사이클(측정 → 진단 → 처방 → 검증)을 만들 수 없다.** v1의 커넥션 풀 실험이 정확히 이 방식으로 설득력을 얻었다(`docs/v1/측정/측정결과_2EC2_커넥션풀.md`의 관찰 → 통제 → 재관찰).

**따라서 DB 분리는 이번 측정 결과를 받은 뒤의 후속 실험이지, 지금 미리 할 일이 아니다.**

#### 참고 — 그래도 분리해야 한다면

RDS 대신 **별도 EC2에 도커 MySQL**을 쓰는 편이 낫다. c5.large 2대 추가($1.7/일, RDS의 절반)로 고정 성능을 유지하면서, compose에서 mysql 서비스만 떼고 연결 문자열을 바꾸면 되어 30분이면 끝난다. RDS의 장점(자동 백업, Performance Insights)은 이번 측정에 필요 없다.

#### 결과 문서에 기록할 것

> "프로덕션이라면 RDS Multi-AZ + 자동 백업이 맞다. 이번엔 시간·비용 대비 효용과 '병목이 확인되면 그때 분리한다'는 실험 순서를 고려해 컨테이너 MySQL을 유지했고, 자원 귀속은 cAdvisor로 컨테이너 단위 분리 관측했다."

### 4-3. 구성 A를 코드 변경으로부터 격리하는 법

**문제:** 레포가 하나라서, CI/CD를 그대로 두면 코드 수정 시 구성 A 환경까지 새 코드로 갱신된다. 그러면 "구성 A 재측정"이 **다른 코드로 재는 것**이 되어 비교가 성립하지 않는다.

#### 1순위 — 측정 중 `main` 브랜치 푸시 금지

CI/CD가 안 돌면 아무것도 안 바뀐다. 사용자·코드팀과 **"측정 시작~종료까지 main 푸시 금지"**를 명시적으로 합의하라. 하루짜리 작업에서는 이것만으로 대부분 해결된다.

#### 2순위 — 보험 (2분이면 된다, 권장)

**(a) CI/CD는 이미 커밋 SHA 태그를 붙이고 있다 — 새로 만들 필요 없다**

```yaml
tags: |
  ${{ secrets.DOCKER_USERNAME }}/keeping-monolith:latest
  ${{ secrets.DOCKER_USERNAME }}/keeping-monolith:${{ github.sha }}
```

Docker Hub에 **모든 커밋 버전이 이미 쌓여 있다.** 측정 시작 시점의 커밋 SHA만 메모해두면 된다.

**(b) compose가 태그를 변수로 받도록 (git에 커밋)**

```yaml
image: ${DOCKER_USERNAME}/keeping-monolith:${IMAGE_TAG:-latest}
```

**(c) 서버별 `.env` — `.env`는 git에 없는 로컬 파일이라 서버마다 독립적이다**

| 서버 | `.env` |
|---|---|
| keeping-stage1 | `IMAGE_TAG=<측정 시작 시점 커밋 SHA>` |
| keeping-main-service / payment-service | `IMAGE_TAG=latest` |

**(d) GitHub Secrets에 stage1 IP를 넣지 마라.** Actions는 `host: ${{ secrets.EC2_HOST_MAIN }}`에 적힌 서버만 접근한다.

`.env`를 고쳐도 자동 반영되지 않는다. 해당 서버에서 `docker compose pull && docker compose up -d`를 직접 실행해야 한다(Actions 재실행 불필요). 상세는 `docs/infra/배포파이프라인_정리.md`.

#### ⚠️ 측정 대상 코드 버전

**코드팀의 작업 1(LOT 만료 처리)·작업 2(대사 배치)가 완료된 커밋을 기준으로 측정하라.** 그 전 코드로 구성 A를 재고 이후 코드로 구성 C를 재면 비교가 성립하지 않는다.

**단, Phase 0(인프라 구축)은 코드와 무관하므로 지금 즉시 시작하라.** 코드팀 작업을 기다려야 하는 건 Phase 1부터다.

### 4-4. 네트워크 · 보안그룹

```
[Vercel 프론트]
   │ next.config.js rewrites
   ├── /api/qr/* ──→ keeping-payment-service :80
   └── /api/*    ──→ keeping-main-service    :80

VPC 1개, 퍼블릭 서브넷, 단일 AZ (NAT Gateway 미사용)
```

**보안그룹은 IP가 아니라 "상대 보안그룹 참조"로 구성하라.** IP를 관리할 필요가 없어지고, 인스턴스를 재생성해도 안 깨진다.

```
sg-main     : 80   ← 0.0.0.0/0            (공개 API)
              8080 ← sg-payment, sg-ops    (내부 API + 부하 생성)
              exporters ← sg-ops
sg-payment  : 80   ← 0.0.0.0/0
              8081 ← sg-main, sg-ops
              exporters ← sg-ops
sg-stage1   : 80   ← 0.0.0.0/0
              8080/8081 ← sg-ops
              exporters ← sg-ops
sg-ops      : 9090, 3000 ← 관리자 IP
```

#### ⚠️ 8080/8081을 0.0.0.0/0으로 열지 마라

`CLAUDE.md`에 명시되어 있다:

> "Nginx는 포트 80 외부 트래픽에 대해서만 `/internal/*` 차단 — EC2 간 직접 포트 통신은 **AWS Security Group이 보호**"

즉 **8080/8081 직접 접근을 막는 것은 보안그룹이 유일한 방어선이다.** 전면 개방하면:

```
누구나 → http://<IP>:8080/internal/wallets/{id}/stores/{id}/capture
         X-Internal-Auth: internal-service-token-12345
      → 임의 지갑에서 자금 차감 가능
```

그 토큰은 `.env.example`에 누락되어 하드코딩 기본값으로 떨어지고, 그 값이 문서에 적혀 있다(§1-4). **부하 생성 때문에 열려던 것이라면 `sg-ops`만 추가하면 된다.** k6는 ops 인스턴스에서 돈다.

### 4-5. ★ 공용 Redis를 쓰지 않는 이유 (검토했으나 기각 — 문서에 남길 것)

"공용 Redis를 두면 webhook 동기화가 불필요해지지 않나"라는 안을 검토했다. **기각한다.**

- **새로운 공유 자원이 생긴다.** main 트래픽이 Redis를 포화시키면 결제도 함께 죽는다. 분리로 없애려던 문제를 다른 계층에 다시 만드는 셈
- **Redis는 싱글 스레드다.** 무거운 명령 하나가 전체를 블로킹한다. DB 경합보다 격리가 더 나빠질 수 있다
- **SPOF가 생긴다.** 현재는 payment의 Redis가 죽어도 main은 멀쩡하고, main이 죽어도 payment는 캐시로 버틴다
- webhook은 v1에서 **단조 version + tombstone**으로 순서·중복을 이미 방어하고, 캐시 워밍으로 자가치유된다

이 판단을 결과 문서에 기록하라.

---

## 5. 측정 설계

### 5-1. 구성

| ID | 이름 | 인스턴스 | 구성 | 하루 계획 |
|---|---|---|---|---|
| **A** | 단일 호스트 (co-located) | keeping-stage1 | 두 서비스 + MySQL + Redis + Nginx 한 대에. Prometheus/Grafana **제외** | ✅ 필수 |
| **C** | 분리 + 캐시 | main + payment | `CACHE_MODE=WRITE_THROUGH` (현재 프로덕션 구조) | ✅ 필수 |
| **B** | 분리 + 캐시 없음 | main + payment | `CACHE_MODE=NONE` | ⏸ 시간 남으면 |

**B는 우선순위가 낮다.** v1 매트릭스에 PUSH vs NONE 비교가 이미 있고, Q1·Q2는 A vs C만으로 답이 나온다.

**구성 A를 "모놀리식"이라고 부르지 마라.** 컨테이너는 여전히 2개다. 정확한 이름은 **"단일 호스트 구성(co-located)"**이고, 측정하는 것은 "한 프로세스인가"가 아니라 **"자원을 공유하는가"**다. 코드를 합치지 않았는데 "모놀리식으로 되돌려 측정했다"고 쓰면 거짓이 된다.

**코드 병합은 하지 않는다.** `IdempotencyKey` 클래스·테이블 충돌, ACL 5개 제거, 빈 충돌, 스키마 재설계, 의존성 버전 충돌(Java 21 vs 17)로 2~3일이 들고, 그 과정의 버그가 측정값을 오염시킨다.

**구성 A로 충분한 이유:** A에서도 main-service의 톰캣 풀은 프론트 트래픽과 payment-service의 `/internal` 호출이 공유하고, CPU·DB·디스크도 전부 공유된다. 문제의 본질인 자원 경합이 모두 재현된다.

### 5-2. 부하 스윕

```
배경 부하 (main-service 대상: 지갑조회 / 매장목록 / 메뉴조회)
    0 → 150 → 500 VU   (하루 계획: 3점)
    여유 있으면 0 → 50 → 150 → 300 → 500

동시 측정 (결제 플로우)
    QR 생성 → 스캔 → Intent 생성 → Approve
    p50 / p95 / p99 / 에러율
```

점 2개가 아니라 **곡선**을 그려야 어디서 꺾이는지 보인다. 3점이면 꺾이는 지점은 충분히 드러난다. **포화에 도달할 때까지 VU를 올려라.** 단 §2-3대로 ops CPU가 80%를 넘으면 부하 생성기 병목이니 그 지점 이상은 무효다.

### 5-3. 통제변인 — 포화를 정밀하게 만드는 손잡이

부하만으로 포화가 안 되면 자원을 좁힌다. **한 번에 하나씩만.**

| 변인 | 설정 | 재현하는 병목 | 하루 계획 |
|---|---|---|---|
| **컨테이너 CPU** | `cpus: 2.0 → 1.0 → 0.5` | CPU 부족 | ✅ 1순위 |
| 톰캣 스레드 | `server.tomcat.threads.max: 200 → 20` | 스레드풀 경합 | ✅ 2순위 |
| Hikari 풀 | `hikari.maximum-pool-size → 5` | DB 커넥션 경합 | ⏸ |
| MySQL 커넥션 | `max_connections → 30` | DB 수용 한계 | ⏸ |

**컨테이너 CPU 제한이 1순위다.** 인스턴스를 작게 하는 것보다 정확하고, 좁힌 정도를 숫자로 말할 수 있다(§2-1).

v1에 선례가 있다 — `docs/v1/측정/측정결과_2EC2_커넥션풀.md`에서 임시포트 범위를 1,000개로 좁혀 포트 고갈을 재현했다. **"정상 조건에선 안 터지지만 조이면 이렇게 터진다"**는 정당한 실험 방식이다. 단, 조인 조건의 배수를 정상 조건 성능처럼 쓰면 안 된다.

### 5-4. 매 러닝마다 수집할 지표 (전부, 예외 없이)

| 계층 | 지표 | 병목 신호 |
|---|---|---|
| **부하 생성기** | ops CPU, k6 `dropped_iterations` | **80%↑ 또는 drop>0 = 측정 무효** |
| **호스트** | node_exporter: CPU `us`/`sy`/`wa`, load, **디스크 await/IOPS** | `wa`↑ = 디스크 IO |
| **컨테이너** | cAdvisor: 컨테이너별 CPU·메모리 | **누가 먹었는지 특정** |
| **웹** | `tomcat_threads_busy_threads` / `_config_max` | max 도달 = 스레드 경합 |
| **커넥션** | `hikaricp_connections_active`/`_pending`/`_timeout_total` | pending>0 = 대기 |
| **DB** | mysqld_exporter: `Threads_running`, `Innodb_row_lock_waits`, slow query | 락 대기·느린 쿼리 |
| **Redis** | redis_exporter: ops/sec, `blocked_clients`, latency | 캐시·QR 토큰 경로 |
| **앱** | `http_server_requests_seconds` p95 **by URI** | `/internal/*` vs 나머지 |
| **JVM** | heap, GC pause | GC 압박 |

### 5-5. ★ 병목 판정 결정 트리 (측정 후 이 표로 결론을 낸다)

| 관측 패턴 | 병목 | 처방 |
|---|---|---|
| ops CPU 80%↑ / `dropped_iterations`>0 | **부하 생성기** | **측정 무효.** ops 증설 또는 분산 |
| CPU `wa`↑, 디스크 await↑ | **디스크 IO** | gp3 IOPS 상향. gp2였다면 즉시 교체 |
| hikari `pending`↑, MySQL `Threads_running` 낮음, CPU 여유 | 커넥션풀 **크기** | 풀 확대. Little's Law로 근거 |
| hikari `pending`↑ + `Threads_running`↑ + slow query↑ | **DB 처리 능력** | 인덱스·쿼리 튜닝. 풀만 키우면 악화. **DB 인스턴스 분리 검토** |
| 톰캣 `busy` = max, hikari `active` 여유 | **스레드풀** / 외부 대기 | 스레드 확대, 비동기화, **`/internal` 전용 커넥터** (코드팀 작업 3) |
| 컨테이너 CPU(앱) 100%, 나머지 여유 | **앱 연산** | 스케일업/아웃. 풀 조정 무의미 |
| 컨테이너 CPU(mysql) 100% | **DB 연산** | 쿼리 튜닝 또는 DB 분리 |
| Redis ops↑ / `blocked_clients`↑ | **Redis** | 명령 최적화, 파이프라이닝 |

**이 표가 Q1의 답이자 코드팀 작업 3의 방향을 결정한다.** CPU가 병목이면 풀을 나눠도 소용없다는 것을 명확히 전달하라.

### 5-6. 추가 측정 항목

1. **Approve 구간 분해** ✅ — `POST /approve` 안에서 main-service를 두 번 호출한다(`/internal/customers/{id}/pin-verify`, `/internal/wallets/.../capture`). **각각 몇 ms인지 분리 측정하라.** v1에서 Intent p95 134ms vs Approve p95 530ms로 4배 차이가 났고, 이 차이의 출처가 코드팀 작업 4(PIN 토큰화)의 근거가 된다.
2. **정합성 판정** ✅ — 부하 종료 후 `SUM(lot.amount_remaining) == balance` 확인. **코드팀의 대사 배치를 단독 실행해서 판정한다.** k6는 HTTP 응답까지만 보므로 이게 없으면 정합성은 검증되지 않는다.
3. **실패 모드** ⏸ — main-service를 완전히 정지시키고 결제 시도. 몇 초 만에 실패하는가 / Circuit Breaker가 열리는가.
4. **복구 지표** ⏸ — 결제 중 main-service를 죽여 `UNCERTAIN` 건을 만든 뒤, 복구 스케줄러(10초 주기, ShedLock)가 몇 초 만에 정리하는가.

### 5-7. 측정 위생 (하나라도 어기면 재실행)

1. **워밍업 후 측정.** JIT·커넥션풀 충전·캐시 워밍이 끝난 뒤부터. 첫 30~60초는 버린다.
2. **각 조합 최소 2회 반복**하고 **편차를 기록**하라. v1의 -11%는 노이즈였을 가능성이 크다. **편차 없는 단일 측정값은 결론의 근거가 될 수 없다.**
3. **한 번에 한 변수만.**
4. **데이터 규모 확인.** v1 시딩은 Customer 100 / Store 20 / Menu 200 / Wallet 100이었다. **지갑 수를 최대 VU 이상으로** 늘려라. 같은 지갑에 부하가 집중되면 비관락 경합이 병목으로 잡혀 측정이 오염된다.
5. **러닝 사이 상태 초기화.** 컨테이너 재시작 또는 충분한 쿨다운.
6. **k6는 반드시 ops 인스턴스에서.** 그리고 ops 자체 CPU를 함께 기록.
7. **모든 러닝에 이미지 태그와 커밋 SHA를 기록.**

### 5-8. 인증 우회

부하테스트 백도어: `LOADTEST_BACKDOOR_ENABLED=true` + `loadtest` 프로필, 헤더 `X-Test-User-Id` / `X-Test-Role`. **측정 종료 후 반드시 끄고 그 사실을 기록에 남겨라.**

### 5-9. 재활용할 자산 (새로 짜지 마라)

```
k6/performance-comparison/01-background-load.js   배경 부하
k6/performance-comparison/02-qr-payment-flow.js   결제 플로우
k6/performance-comparison/common.js
k6/performance-comparison/results/                v1 결과 로그
monitoring/load-tests/                            시나리오 세트 + 프로필
monitoring/load-tests/data/init-test-data.sql     시딩 SQL
monitoring/prometheus.yml                         ← 포트 수정 + exporter 추가 필요
```

### 5-10. ★ 하루 시간 예산

| 블록 | 내용 | 예상 |
|---|---|---|
| Phase 0 | EC2 4대 + exporter 4종 + 대시보드 + 함정 7개 수정 | 2~3h |
| Phase 1 | 구성 A — 스윕 3점 × 2회 + 통제변인 + 부가측정 | 2h |
| Phase 2 | 구성 C — 동일 | 2h |
| Phase 3 | 분석 · Q1/Q2 판정 · 문서 | 1~2h |
| — | **합계** | **7~9h** |

**구성 B, 통제변인 하위 2종, 실패 모드·복구 지표는 시간이 남을 때만 한다.** 시간이 부족하면 **반복 횟수를 줄이지 말고 항목을 줄여라** — 편차 없는 데이터는 쓸모가 없다.

Kafka(Phase 4)는 오늘 하지 않는다.

---

## 6. 실행 순서

### Phase 0 — 인프라 + 측정 신뢰성 (코드팀과 무관, 즉시 시작)

- [ ] **§1 함정 7개 수정** (특히 1번 이미지 이름 불일치 — 안 고치면 구성 A가 안 뜬다)
- [ ] EC2 4대 생성 — **c5.large × 4, gp3 30GB, 같은 AZ, EIP 4개**
- [ ] 보안그룹 4개 (§4-4, 상대 보안그룹 참조 방식)
- [ ] **keeping-ops 먼저 구축** — Prometheus + Grafana + k6
- [ ] exporter 4종 추가 — cAdvisor, node_exporter, mysqld_exporter, redis_exporter
- [ ] compose에 컨테이너별 `cpus` / `mem_limit` 추가 (통제변인 겸용)
- [ ] compose `IMAGE_TAG` 변수화 + 서버별 `.env` (§4-3)
- [ ] GitHub Secrets에 stage1 IP **넣지 않기**
- [ ] Grafana 대시보드 — §5-4 지표가 한 화면에 (ops 자체 CPU 포함)
- [ ] **사용자·코드팀과 "측정 중 main 푸시 금지" 합의**

### Phase 1 — 구성 A (단일 호스트)

- [ ] 코드팀 작업 1·2 완료 확인 → **그 커밋 SHA 기록**
- [ ] keeping-stage1에 `docker-compose.msa.yml` 기반 배포 (**Prometheus/Grafana 제외**)
- [ ] 시딩 (지갑 수 ≥ 최대 VU)
- [ ] 스모크 테스트 — 결제 e2e 1건 성공 확인
- [ ] 워밍업 러닝
- [ ] 부하 스윕 0/150/500 VU, 각 2회
- [ ] 포화 미도달 시 컨테이너 `cpus` 축소 → 그래도 안 되면 톰캣 스레드 20
- [ ] Approve 구간 분해
- [ ] 대사 실행 (코드팀 산출물)
- [ ] 측정 종료 후 keeping-stage1 **stop** (삭제 금지)

### Phase 2 — 구성 C (분리 + 캐시)

- [ ] keeping-main-service / keeping-payment-service 배포
- [ ] §1의 함정 전수 재확인 (특히 `QR_SERVICE_URL`)
- [ ] Phase 1과 **완전히 동일한 절차** 반복
- [ ] (시간 남으면) 구성 B — `CACHE_MODE=NONE`

### Phase 3 — 분석 + 판정

- [ ] 구성 × 부하 × 통제변인 결과 표 (+ 편차)
- [ ] 배경부하 대비 결제 p95 **곡선** (A / C)
- [ ] §5-5 결정 트리로 **Q1 판정**
- [ ] A vs C 비교로 **Q2 판정**
- [ ] 코드팀에 전달할 요약 작성

### Phase 4 — Kafka (오늘 아님, 별도 일정)

**목적이 다르다.** 앞 Phase들은 "측정해서 판정"이지만, 이 단계는 **알림 파이프라인에 Kafka를 도입해 이벤트 기반 처리를 학습**하는 것이다. **성능 개선을 증명하는 게 목표가 아니다.**

- keeping-ops에 Kafka 단일 브로커 (KRaft 모드 — ZooKeeper 불필요)
- 알림 발송을 동기 HTTP 호출 → 이벤트 발행/구독으로 전환
- 소비자 그룹 · 파티션 · 오프셋 · 리밸런싱 동작 관찰 기록
- 브로커를 죽였을 때 결제가 영향받지 않는지 확인 (알림만 지연되어야 정상)

**측정은 선택이다.** 이 단계의 산출물은 숫자가 아니라 **"무엇을 배웠는가"**다.

**코드팀이 알아야 할 것:** Kafka를 넣는 순간 "DB 커밋 + 이벤트 발행"의 이중 쓰기 문제가 새로 생긴다. DB는 커밋됐는데 발행 직전에 죽으면 이벤트가 유실된다. 알림 정도면 감수 가능하지만, **결제 상태 전파에 쓰려면 Transactional Outbox가 필요하다.**

---

## 7. 산출물

```
docs/v2/측정결과_부하격리/
├── README.md          구성·부하·환경·실행 절차 (재현 가능하게)
├── raw/               k6 원본 로그 (구성×부하×통제변인×회차)
├── metrics/           Prometheus 스냅샷 / CSV
├── grafana/           포화 순간 대시보드 스크린샷
└── result.md          결과 표 + Q1/Q2 판정
```

`result.md`에 반드시 포함:

- 환경 명세 — 인스턴스 타입, EBS 타입, **이미지 태그 + 커밋 SHA**, 시딩 규모, AZ
- 구성 × 부하 × 통제변인별 결제 p50/p95/p99 + **편차**
- 배경부하 대비 결제 p95 **곡선** (A / C)
- 계층별 포화 지표 표 — **각 조합에서 무엇이 먼저 천장을 쳤는가**
- **부하 생성기가 병목이 아니었다는 증거** (ops CPU, dropped_iterations)
- **Q1 판정** — 병목의 정체, §5-5 결정 트리의 어느 행인지, 근거 지표
- **Q2 판정** — 분리가 결제를 지켰는가, 어느 부하 구간부터 차이가 나는가
- **DB를 EC2 안에 둔 이유** (§4-2) · **공용 Redis 기각 이유** (§4-5)
- **한계와 미검증 항목** — 반드시 별도 절로. 시간 부족으로 생략한 항목을 모두 명시

---

## 8. 지켜야 할 원칙

1. **정직하게 써라.** v1 문서의 미덕이 그것이다 — "처리량은 개선되지 않았다, 가치는 안정성이다", "포트 고갈은 이 부하에선 실제로 발생하지 않았다(예방적 개선)". 포장하지 마라.
2. **포화를 못 시켰으면 그렇게 적어라.** 포화 없이 나온 "격리됐다"는 결론은 쓰지 마라. 그게 v1이 실패한 이유다.
3. **구성 A를 "모놀리식"이라 부르지 마라.** 코드를 합치지 않았다. "단일 호스트 구성"이다.
4. **편차 없는 단일 측정값으로 결론 내지 마라.**
5. **keeping-stage1을 삭제하지 마라.**
6. **생략한 항목은 반드시 기록하라.** 시간이 부족해 안 한 것은 괜찮지만, 안 했다는 사실을 숨기면 안 된다.
7. **코드 로직은 건드리지 마라.** 설정·환경변수·인프라·모니터링·CI 설정만. 계측 코드가 꼭 필요하면 먼저 물어봐라.
8. **금지 표현** — "장애를 해결했다", "처리량을 N배 높였다". **권장** — "관찰했다", "측정했다", "예방했다", "검증했다".

---

## 9. 코드팀과의 접점

다른 대화창에서 코드 담당이 병행 작업 중이다. 물리는 지점 넷:

1. **작업 1·2 완료 시점** — 측정 대상 커밋이 결정된다. 그 전엔 Phase 1을 시작하지 마라. (Phase 0은 무관하니 먼저 진행)
2. **대사 배치** (작업 2) — §5-6의 정합성 판정 도구. 단독 실행 가능한 형태로 받아라.
3. **Q1 판정 결과** — 코드팀 작업 3(`/internal` 자원 격리)의 방향이 여기서 결정된다. 나오면 즉시 전달.
4. **Approve 구간 분해 결과** — 코드팀 작업 4(PIN 토큰화)의 근거.

중간 결과는 `docs/v2/` 아래에 파일로 남겨라. 그래야 상대 대화창이 읽을 수 있다.

---

## 10. 시작하기 전에

다음을 먼저 읽어라:

- `backend/docs/v2/README.md` — 이번 작업 전체 계획
- `backend/docs/infra/배포파이프라인_정리.md` — CI/CD·Docker Hub·`.env` 동작 방식
- `backend/docs/v1/README.md` — 이전 버전 맥락 (특히 §3 측정 결과)
- `backend/docs/v1/측정/측정결과_2EC2_커넥션풀.md` — **성공적인 측정의 본보기. 톤과 방법론을 그대로 따라라**
- `backend/k6/performance-comparison/README.md` + `results/matrix-result.md` — 실패한 측정. 왜 실패했는지 확인
- `backend/CLAUDE.md` — 아키텍처·환경변수

그다음 **Phase 0 계획을 제시하고 승인을 받아라.** EC2 4대(c5.large × 4, gp3 30GB, 하루 약 $3.4)는 사전 승인이 필요하다.
