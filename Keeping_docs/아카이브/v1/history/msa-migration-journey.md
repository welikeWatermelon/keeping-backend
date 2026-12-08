---
title: MSA 이행 여정
tags: [아카이브, history]
created: 2026-12-06
updated: 2026-12-06
---

# MSA 이행 여정

모놀리식 Keeping 백엔드에서 QR 결제 서비스를 떼어내 별도 Spring Boot 프로세스와 EC2로 분리한 기록. 설계 의도와 수치를 중심으로, 지나간 이야기로 정리한다. 현재 시스템 상태는 [../architecture/overview.md](../architecture/overview.md)를 참고.

## 1. 배경과 목표

2026년 초, Keeping은 단일 Spring Boot 인스턴스에 15개 도메인을 담고 있었다. QR 결제는 점심시간에 트래픽이 10배 튀는 성격이라, 같은 JVM에 있는 회원·매장·알림까지 함께 영향을 받았다. 혼합 부하에서 QR 응답 P95가 평소 대비 4.2배까지 늘어나는 것이 수차례 측정되었다.

목표는 세 가지였다.

1. QR 결제의 **독립 스케일 아웃**
2. QR 장애가 본체 기능까지 퍼지지 않도록 하는 **격리**
3. QR 팀이 본체 배포 일정에 구애받지 않도록 하는 **배포 독립성**

단, 이 단계에서는 **DB 분리까지 가지 않았다**. MySQL과 Redis는 공유하면서 논리적 DB만 분리(`keeping` / `payment_service`). 리스크 최소화를 우선했다.

## 2. Phase 0 — 도메인 디커플링 (2026-01-27)

서비스를 나누기 전에 엔티티 간 직접 참조부터 끊었다. 기존에는 `Transaction`이 `@ManyToOne Customer`, `Store`, `Wallet`을 직접 들고 있었는데, 이 상태 그대로 테이블을 나누면 JPA 연관관계가 깨진다.

대응:

- `@ManyToOne/@OneToOne`의 크로스 도메인 참조를 **`Long customerId` 같은 ID 참조로 전환**(약 14개 엔티티).
- `@OneToMany mappedBy`로 걸려 있던 역방향 컬렉션 제거(Customer 안의 Wallet 리스트 등).
- 크로스 도메인 트랜잭션을 **3-phase** 패턴으로 분리: DB 락 → 외부 API 호출(트랜잭션 밖) → 별도 짧은 트랜잭션에 결과 반영. 특히 결제 취소(`CancelService`)에서 토스 API 호출 중 DB 커넥션을 점유하지 않도록.
- 향후 비동기를 위한 **Outbox 테이블 인프라** 준비. 다만 이 시점에 실제 이벤트 발행은 미사용 — 지금도 `saga_log` 테이블만 있고 소비 로직은 연결되지 않은 상태다.

## 3. QR Service 분리 설계

### 3.1 경계 확정

QR 결제에 필요한 도메인 능력을 정리했다.

- **필요**: QR 토큰 발급, 결제 의도(Intent) 생성, PIN 검증, 자금 캡처, 양쪽 알림.
- **필요 없음**: 회원가입, 매장 CRUD, 통계.

따라서 qr-service는 **도메인 데이터를 소유하지 않고**, monolith의 `/internal/*`을 통해 필요한 순간에 조회·명령한다. 모델 오염을 막기 위해 `qr/acl/` 계층을 두고 monolith DTO는 거기서만 해석했다.

### 3.2 ACL + 캐싱

Store/Menu 같은 변경이 드문 정보는 qr-service 측 Redis에 캐싱하기로 했다. 문제는 정합성이었다. TTL만 길게 두면 점주 메뉴 수정이 고객 화면에 수 분간 반영되지 않는다. 그래서 **PUSH 방식**을 택했다. monolith의 StoreService/MenuService가 CUD 시점에 webhook으로 qr-service 캐시를 즉시 갱신하고, qr-service는 기동 시 전체 데이터를 프리로드한다. Cache Hit 시 monolith 호출이 아예 사라진다. 설계 배경은 [../architecture/ADR-001-push-based-caching.md](../architecture/ADR-001-push-based-caching.md).

### 3.3 장애 격리

자금 쓰기(capture/restore/refund)는 Resilience4j의 **strict** 프로필로 빠르게 실패시키고, `FundsService`는 타임아웃/서킷 오픈을 감지하면 Intent를 **UNCERTAIN**으로 전이시켰다. 이후 `PaymentRecoveryService`(10초 주기)가 monolith에 결제 상태를 재확인하고 필요하면 환불한다. 커넥션 고갈을 막기 위해 **2-phase**로 구현했다(외부 호출은 트랜잭션 밖, DB 반영은 짧은 트랜잭션). 세부는 [../patterns/resilience.md](../patterns/resilience.md).

## 4. EC2 서버 분리 실행 로그 (2026-02-02)

코드상 MSA만 해두고 같은 EC2에서 돌려 봤더니, 단일 서버에서 두 프로세스가 CPU/메모리/네트워크를 공유하면서 성능 저하가 3.6배까지 났다. 결국 **물리 서버를 분리**했다.

| 서버 | 역할 | 인스턴스 타입 | 비고 |
|---|---|---|---|
| EC2-A | qr-service | t3.small | Nginx + qr-service + Redis |
| EC2-B | monolith | t3.medium | monolith + MySQL |

진행 순서:

1. 각 EC2에 Docker·Compose 설치.
2. monolith·qr-service Docker 이미지를 Docker Hub로 푸시.
3. EC2-B에 monolith 컴포즈 올림.
4. EC2-A에 qr-service + Nginx 컴포즈 올림. 보안그룹은 EC2-B의 8080을 **EC2-A 보안그룹만** 접근 가능하도록 제한.
5. Nginx 라우팅 조정. 특히 부하 테스트용 `/api/loadtest/*` 인증 엔드포인트가 monolith를 거치게 설계되어 있었는데, QR 부하 테스트가 간접적으로 monolith 부하를 유발하는 현상을 여기서 발견했다.

자세한 순서는 `../archive/migration/` 아래 원본 실행 로그에 남겨두었다.

## 5. 최종 성능 검증 결과

혼합 부하(QR + 본체 API 동시)에서 측정한 P95 응답 시간.

| 환경 | QR 단독 P95 | 혼합 부하 P95 | 저하 비율 |
|---|---|---|---|
| 모놀리식 단일 서버 | 19.42 ms | 81.61 ms | 4.2× |
| MSA(같은 서버) | 24.72 ms | 88.99 ms | 3.6× |
| **MSA(서버 분리)** | **25 ms** | **43.56 ms** | **1.74×** |

핵심은 **혼합 부하 P95가 88.99 ms → 43.56 ms로 약 52% 개선**되었다는 점. 코드상의 MSA 분리만으로는 성능 격리가 안 됐고, 물리적 분리에서 효과가 나왔다.

## 6. 배운 점

- **코드 분리 ≠ 성능 격리.** 같은 JVM은 물론 같은 서버에서도 CPU/메모리/네트워크가 공유되면 QR 쪽 부하가 본체로 새어 들어간다.
- **비동기를 섣불리 넣지 않는다.** Outbox 테이블은 만들었지만 실제 발행/소비는 이번 단계에서 연결하지 않았다. 동기 REST + 멱등성 + 자동 복구만으로도 충분히 격리 목표가 달성됐고, 비동기는 실제 필요가 생길 때 붙일 수 있도록 뼈대만 남겨뒀다.
- **캐싱은 정합성부터 설계.** TTL 기반 PULL로 시작했다면 점주 쪽 변경이 즉시 반영되지 않는 문제를 뒤늦게 잡으려 했을 것이다. PUSH를 기본으로 두고, 실패 시 PULL/NONE으로 내려오는 구조가 더 간결했다.
- **테스트 측정이 곧 요구사항.** 부하 테스트가 `/api/loadtest/*` 인증을 위해 monolith를 건드리는 걸 발견하기 전까지는, "MSA로 나눴는데 왜 혼합 부하에서 성능이 여전히 나쁠까?"가 미스터리였다.

## 7. 남은 한계

- **DB·Redis 공유**: 아직 한 MySQL 인스턴스에 두 논리 DB. 완전한 MSA는 아니다.
- **Saga/Outbox 미완성**: 테이블만 있고 발행/소비 파이프라인은 연결되지 않음. 복구는 현재 스케줄러 기반.
- **Canary 배포·ALB**: 이 단계에서 도입하지 않음. 배포 리스크는 `docker-compose.msa.yml`로 재현하고 무중단 리로드는 Nginx `reload` 수준에서만 확보.

## 8. 다음 단계

더 나아간 분리 계획은 [[future-service-split-plan]]에 정리되어 있다. 요약하면:

- User / Identity 서비스 별도 분리
- Wallet · Settlement 서비스 분리
- DB 물리 분리 + 이벤트 기반 통신(Kafka)
- ALB + Auto Scaling + Canary

## 9. 참고 원본

원본 실행 로그·보고서는 삭제하지 않고 보존했다:

- `../archive/migration/08-ec2-server-separation-plan.md`
- `../archive/migration/10-ec2-server-separation-guide.md`
- 본 문서의 성능 수치 원본: `docs/msa-migration/12-server-separation-final-report.md` (현재는 본 요약에 통합)
