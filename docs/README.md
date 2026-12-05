# docs/

Keeping 백엔드 문서. 프로젝트 전반 개요는 루트의 [../CLAUDE.md](../CLAUDE.md) 와 [../README.md](../README.md) 를 먼저 참고.

## 구조

```
docs/
├── 아키텍처/       현재 시스템이 어떻게 생겼는가
├── 기술패턴/       공통 기술 패턴
├── 운영/           배포·부하테스트·운영·인프라
├── 측정/           병목 분석·부하 격리 측정
├── 포트폴리오/     포트폴리오·면접 대비 문서
├── decisions.md    의사결정 기록
├── failures.md     실패 기록
└── 아카이브/       v1·v2·v3 작업 로그 (동결, 참조용)
```

---

## 아키텍처/ — "이 기능이 현재 어떻게 되어 있지?"

- [overview.md](./아키텍처/overview.md) — 전체 아키텍처·토폴로지·스택
- [service-communication.md](./아키텍처/service-communication.md) — ACL, `/internal`, `X-Internal-Auth`, webhook
- [jwt-authentication.md](./아키텍처/jwt-authentication.md) — JWT 검증 방식
- [qr-payment-flow.md](./아키텍처/qr-payment-flow.md) · [qr-payment-sequence.md](./아키텍처/qr-payment-sequence.md) — QR 결제 흐름·시퀀스
- [nginx-gateway.md](./아키텍처/nginx-gateway.md) — Nginx 라우팅
- [ADR-001-push-based-caching.md](./아키텍처/ADR-001-push-based-caching.md) — PUSH 캐시 선택 배경
- [ADR-002-payment-stability-enhancement.md](./아키텍처/ADR-002-payment-stability-enhancement.md) — 결제 안정성 보강
- [ADR-003-lot-expiry-and-dual-ledger.md](./아키텍처/ADR-003-lot-expiry-and-dual-ledger.md) — LOT 만료·이중 장부 설계

## 기술패턴/ — "이 기술 패턴을 어떻게 구현했지?"

- [concurrency-and-idempotency.md](./기술패턴/concurrency-and-idempotency.md) — 비관락·원자 UPDATE·멱등성 키
- [resilience.md](./기술패턴/resilience.md) — Resilience4j 3 프로필·UNCERTAIN 복구
- [caching.md](./기술패턴/caching.md) — NONE/PULL/PUSH·웜업·Webhook
- [observability.md](./기술패턴/observability.md) — Prometheus·Brave·Actuator
- [contract-testing.md](./기술패턴/contract-testing.md) — Spring Cloud Contract
- [acl-pattern.md](./기술패턴/acl-pattern.md) — Anti-Corruption Layer
- [ledger-invariant.md](./기술패턴/ledger-invariant.md) — 원장 불변식 체크리스트

## 운영/ — "어떻게 배포하고 운영하지?"

- [배포하기가이드.md](./운영/배포하기가이드.md) — EC2 배포 전체 절차
- [docker-compose.md](./운영/docker-compose.md) — MSA 실행
- [aws-load-test.md](./운영/aws-load-test.md) — EC2 배포 + k6 부하테스트
- [observability-runbook.md](./운영/observability-runbook.md) — 관측 운영
- [배포파이프라인_정리.md](./운영/배포파이프라인_정리.md) — CI/CD 파이프라인

## 측정/ — "병목은 어디였고 어떻게 개선했지?"

- [병목개선_실행절차.md](./측정/병목개선_실행절차.md) — 측정 실행 절차
- [병목개선_JFR가이드.md](./측정/병목개선_JFR가이드.md) — JFR 프로파일링
- [부하격리_result.md](./측정/부하격리_result.md) — 부하 격리 측정 결과
- [최종정리_0825.md](./측정/최종정리_0825.md) — 측정 최종 정리

## 포트폴리오/ — "면접·포트폴리오에서 뭘 보여주지?"

- [최종정리_학습과이력서.md](./포트폴리오/최종정리_학습과이력서.md) — 전체 요약·이력서 문장·면접 Q&A
- [tech-highlights.md](./포트폴리오/tech-highlights.md) — 기술 하이라이트
- [payment-safety-design.md](./포트폴리오/payment-safety-design.md) — 결제 안전 설계
- [loadtest-results.md](./포트폴리오/loadtest-results.md) — 부하테스트 결과
- [interview-qna.md](./포트폴리오/interview-qna.md) — 면접 Q&A
- [technical-review.md](./포트폴리오/technical-review.md) — 기술 리뷰

## 아카이브/ — 작업 로그 (동결)

이전 작업 단계의 프롬프트·워크로그·오케스트레이션 등을 보존. **수정하지 않는다.**

- `아카이브/v1/` — 초기 버전 (MSA 분리, Saga, 멱등성, 캐싱 등)
- `아카이브/v2/` — LOT 만료 수정, 이중 장부 대사, 부하 측정
- `아카이브/v3/` — 알림 비동기화, 트랜잭션 분리, PIN 토큰화, Outbox

---

## 문서를 찾는 법

| 질문 | 위치 |
|---|---|
| 이 기능이 현재 어떻게 돼 있지? | `아키텍처/` |
| 이 패턴을 어떻게 구현했지? | `기술패턴/` |
| 어떻게 배포하지? | `운영/` |
| 병목이 뭐였지? | `측정/` |
| 면접/발표에서 뭘 보여주지? | `포트폴리오/` |
| 왜 이렇게 결정했지? | `decisions.md` → 각 ADR |
| 과거에 뭘 했지? | `아카이브/v1/README.md`, `아카이브/v2/README.md`, `아카이브/v3/README.md` |
