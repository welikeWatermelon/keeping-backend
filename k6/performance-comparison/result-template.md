---
title: QR 결제 성능 비교 결과
tags: [k6]
created: 2026-08-22
updated: 2026-08-22
---

# QR 결제 성능 비교 결과

**테스트 일시**: YYYY-MM-DD
**테스트 환경**: AWS EC2
**테스트 조건**: 배경 부하 __ VU + QR 결제 __ VU, __분간

---

## 결과 비교표

| 단계 | 상황1: 모놀리식 | 상황2: MSA (캐시 없음) | 상황3: MSA + 캐싱 |
|------|---------------|---------------------|-----------------|
| QR 생성 p95 | ms | ms | ms |
| Intent p95 | ms | ms | ms |
| Approve p95 | ms | ms | ms |
| 전체 플로우 p95 | ms | ms | ms |
| 성공률 | % | % | % |
| TPS | /s | /s | /s |

## 개선율

| 비교 | Intent 개선 | Approve 개선 | 전체 개선 |
|------|-----------|-------------|---------|
| 상황1 → 상황2 | % | % | % |
| 상황2 → 상황3 | % | % | % |
| 상황1 → 상황3 | % | % | % |

## Grafana 스크린샷

### 상황1: 모놀리식

- [ ] JVM Heap/GC:
- [ ] HikariCP 커넥션풀:
- [ ] HTTP 요청 처리시간:

### 상황2: MSA (캐시 없음)

- [ ] JVM Heap/GC (모놀리스):
- [ ] JVM Heap/GC (QR Service):
- [ ] HikariCP 커넥션풀:

### 상황3: MSA + 캐싱

- [ ] JVM Heap/GC (모놀리스):
- [ ] JVM Heap/GC (QR Service):
- [ ] Redis 캐시 히트율:

## 분석

### 캐싱 효과 (상황2 vs 상황3)

- Intent: ms → ms (% 개선) — Store/Menu 캐싱 효과
- Approve: ms → ms (% 개선) — 지갑잔액은 캐싱 불가, 제한적 개선

### MSA 분리 효과 (상황1 vs 상황2)

- 스레드풀/DB커넥션풀 분리로 인한 격리 효과

### 결론

-
