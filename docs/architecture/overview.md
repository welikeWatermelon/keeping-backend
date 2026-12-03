# 시스템 아키텍처 개요

## 1. 시스템 한줄

**Keeping**은 선불 포인트 기반 QR 결제 플랫폼. 모놀리식 백엔드(`monolith`)에서 결제 도메인을 분리해 **QR Service**를 독립 프로세스로 운영하며, **Nginx**가 API Gateway 역할을 한다.

## 2. 구성 요소

| 컴포넌트 | 포트 | 런타임 | 주요 책임 |
|---|---|---|---|
| **Nginx** | 80 | nginx:alpine | 경로 기반 라우팅, `/internal/*` 외부 차단 |
| **monolith** | 8080 | Spring Boot 3.5.5 / Java 21 | 인증(OAuth/JWT), 회원, 매장/메뉴, 지갑, 선결제, 알림, 통계 |
| **qr-service** | 8082 | Spring Boot 3.x / Java 17 | QR 토큰 발급, CPQR 결제 의도 생성/승인, UNCERTAIN 자동 복구 |
| **MySQL** | 3306 | mysql:8.0 | `keeping`(monolith) + `payment_service`(qr-service) 두 논리 DB |
| **Redis** | 6379 | redis:7-alpine | JWT Refresh 싱글세션, QR 토큰 TTL, WRITE_THROUGH 캐시 |

HTTPS는 Nginx에 직접 설정되어 있지 않으며 상위 로드밸런서(ALB 등)에서 처리하는 것을 가정.

## 3. 배포 토폴로지

```
                   ┌────────────── Client ──────────────┐
                   │ (Android / iOS / 웹)               │
                   └──────────────┬────────────────────┘
                                  │ HTTPS (상위 LB에서 종단)
                                  ▼
                   ┌──────── Nginx :80 ────────┐
                   │  경로 라우팅 + /internal 차단 │
                   └──┬──────────────────┬──────┘
          /api/qr      │                  │     기타 경로
          /cpqr/*      │                  │
          /payments/*  │                  │
                       ▼                  ▼
           ┌──────────────────┐  ┌──────────────────┐
           │ qr-service :8082 │  │  monolith :8080  │
           └──────┬───────────┘  └───┬──────────────┘
                  │  REST (동기, ACL) │
                  │  Webhook (캐시)   │
                  ▼                  ▼
           ┌──────────┐          ┌──────────┐
           │  Redis   │◄─────────┤  MySQL   │
           └──────────┘          └──────────┘
```

### 내부 통신 원칙

- **qr-service → monolith**: `/internal/*` 호출, `X-Internal-Auth` 헤더 필수 (Nginx + 앱 이중 검증)
- **monolith → qr-service**: WRITE_THROUGH 캐시 webhook (`/internal/cache/stores/*`, `/internal/cache/menus/*`)
- **JWT 공유**: 두 서비스가 동일한 `JWT_SECRET`으로 각자 검증 (Nginx는 검증하지 않음)

## 4. 저장소 레이아웃

```
C:/keeping/
├── backend/                            # 백엔드 저장소 루트 (.git, .gitignore 위치)
│   ├── CLAUDE.md, README.md
│   ├── docker-compose.msa.yml          # MSA 전체 실행
│   ├── docker-compose.yml              # wiremock 전용(외부 API 모킹)
│   │
│   ├── monolith/                       # 독립 Spring Boot 프로젝트 (포트 8080)
│   │   ├── build.gradle, settings.gradle, Dockerfile
│   │   ├── src/main/java/com/ssafy/keeping/
│   │   │   ├── KeepingApplication.java
│   │   │   ├── domain/                 # 15개 도메인(auth, charge, wallet, ...)
│   │   │   └── global/                 # config, exception, response, s3, security
│   │   └── src/main/resources/         # application.yml 등
│   │
│   ├── qr-service/                     # 독립 Spring Boot 프로젝트 (포트 8082)
│   │   ├── build.gradle, settings.gradle, Dockerfile
│   │   └── src/main/java/com/ssafy/keeping/qr/
│   │       ├── acl/                    # ACL 계층 (monolith 호출)
│   │       ├── domain/
│   │       │   ├── idempotency/
│   │       │   ├── intent/             # Payment Intent + 복구
│   │       │   └── qr/                 # QR 토큰/세션
│   │       ├── config/, security/, common/
│   │       └── loadtest/
│   │
│   ├── gateway/nginx.conf              # API Gateway 라우팅
│   ├── monitoring/                     # Prometheus/Grafana 설정
│   ├── mysql/init/                     # MySQL 초기화 SQL (docker-compose가 자동 로드)
│   ├── k6/                             # 부하테스트 3세트 (prepayment/performance-comparison/aws-loadtest)
│   ├── deploy/                         # 서비스별 배포 compose (monolith/nginx/qr-service/redis)
│   ├── wiremock/                       # 외부 API 모킹
│   └── docs/                           # 본 문서 포함
│
└── frontend/                           # Next.js 프론트엔드 (별도 애플리케이션)
```

## 5. 기술 스택 요약

| 계층 | 선택 |
|---|---|
| 프레임워크 | Spring Boot 3.5.5, Spring Cloud 2024.0.0 |
| 데이터 | Spring Data JPA, MySQL 8, H2(테스트), Testcontainers |
| 캐시/세션 | Spring Data Redis |
| 보안 | Spring Security, OAuth2 Client(Kakao), jjwt **0.12.5(monolith)** / **0.12.3(qr-service)**, BouncyCastle |
| 외부 연동 | Toss Payments, Firebase Admin(FCM), AWS S3, Clova OCR, OpenAI, CoolSMS |
| 통신 | WebClient, Apache HttpClient5, RestTemplate |
| 회복탄력성 | Resilience4j 2.2.0 (qr-service), Spring Retry (monolith webhook) |
| 관측 | Micrometer + Prometheus + Brave Tracing, Zipkin reporter(비활성) |
| 계약 테스트 | Spring Cloud Contract 4.1.4 |
| 기타 | Springdoc OpenAPI **2.7.0(monolith)** / **2.3.0(qr-service)**, Spring Cloud Contract 4.1.4 |

## 6. 관련 문서

- [service-communication.md](./service-communication.md) — ACL + /internal + 인증
- [jwt-authentication.md](./jwt-authentication.md) — JWT 검증
- [qr-payment-flow.md](./qr-payment-flow.md) — QR 결제 전체 흐름
- [nginx-gateway.md](./nginx-gateway.md) — Nginx 라우팅
- [ADR-001-push-based-caching.md](./ADR-001-push-based-caching.md) — 캐시 전략 결정
- [ADR-002-payment-stability-enhancement.md](./ADR-002-payment-stability-enhancement.md) — 결제 안정성
- 구현 패턴 → [../patterns/](../patterns/)
- 운영 가이드 → [../operations/](../operations/)
- 이행 기록 → [../history/msa-migration-journey.md](../history/msa-migration-journey.md)
