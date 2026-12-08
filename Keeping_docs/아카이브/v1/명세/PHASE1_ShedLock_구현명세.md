---
title: Phase 1 — ShedLock 복구 스케줄러 분산락 구현 명세 (코딩 에이전트용)
tags: [아카이브, 명세]
created: 2026-12-06
updated: 2026-12-06
---

# Phase 1 — ShedLock 복구 스케줄러 분산락 구현 명세 (코딩 에이전트용)

> 워크플로: 이 명세대로 구현 + 컴파일 + (가능하면)테스트. 대상은 **qr-service**.

## 0. 목적

qr-service `PaymentRecoveryService.recoverPeriodically()`(@Scheduled, 10초)가 **in-JVM AtomicBoolean**으로만 중복 실행을 막고 있어, **다중 인스턴스/재배포 겹침 시 같은 미확정 결제를 두 인스턴스가 동시에 복구 → 이중 환불/이중 처리** 위험이 있다. **ShedLock 분산락**으로 "동시에 한 인스턴스만 복구"를 보장한다.

## 1. 현재 상태

**파일:** `qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/PaymentRecoveryService.java`
- `@Scheduled(fixedRate = 10000) public void recoverPeriodically()` (≈73)
- 가드: `hasRecoveryTarget`(복구 대상 존재) + `isRecovering`(중복 실행) — 둘 다 `AtomicBoolean` = **한 JVM 안에서만 유효**
- qr-service는 `spring-boot-starter-data-redis` 사용 중 → **분산락 저장소로 qr-redis 활용 가능**

## 2. 목표 설계

`recoverPeriodically()`에 **ShedLock `@SchedulerLock`** 적용. 락 저장소는 **Redis(qr-redis)**. 분산락이 cross-instance 중복 실행을 막고, 인스턴스가 복구 도중 죽어도 `lockAtMostFor` 후 자동 해제된다.

- `isRecovering`(AtomicBoolean)은 ShedLock이 대체(분산+단일 모두 커버) → 제거 또는 유지(무해). 명세 권장: **제거**하고 ShedLock에 일임.
- `hasRecoveryTarget`(복구 대상 유무 최적화)은 **로컬 최적화로 유지**해도 됨(정합성은 ShedLock이 보장).

## 3. 구현 항목

### 3-1. 의존성 추가 — `qr-service/build.gradle`

```
implementation 'net.javacrumbs.shedlock:shedlock-spring:5.16.0'
implementation 'net.javacrumbs.shedlock:shedlock-provider-redis-spring:5.16.0'
```

(Spring Boot 3.5 호환 5.x. 버전 충돌 시 5.x 최신으로 조정)

### 3-2. 설정 클래스 신규 — `qr-service/.../config/ShedLockConfig.java`

```java
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "PT5M")
public class ShedLockConfig {
    @Bean
    public LockProvider lockProvider(RedisConnectionFactory connectionFactory) {
        return new RedisLockProvider(connectionFactory, "qr-recovery");
    }
}
```

(`RedisLockProvider`는 `net.javacrumbs.shedlock.provider.redis.spring.RedisLockProvider`. 두 번째 인자는 락 키 prefix(environment) — 임의값)

### 3-3. 스케줄러 메서드에 락 적용 — `PaymentRecoveryService.recoverPeriodically()`

```java
@Scheduled(fixedRate = 10000)
@SchedulerLock(name = "paymentRecovery",
               lockAtMostFor = "PT5M",   // 복구가 최장 5분 — 인스턴스 死 시 이후 자동 해제
               lockAtLeastFor = "PT1S")  // 너무 빠른 재획득 방지
public void recoverPeriodically() { ... 기존 로직 ... }
```

- `import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;`
- `isRecovering` 관련 코드 제거(또는 유지). `hasRecoveryTarget` 조기 return은 그대로 둬도 됨(락 획득 후 내부에서 체크).

> **lockAtMostFor 산정**: doRecover()가 복구 대상마다 외부 HTTP를 호출하므로 최악 실행시간을 넉넉히 잡는다. 대상 多 + 모놀리스 지연 시 길어질 수 있으니 5분으로 시작, 운영 데이터로 조정.

## 4. 주의사항

1. ShedLock은 `@Scheduled` 메서드에 직접 `@SchedulerLock`을 붙여야 동작(프록시). 다른 빈에서 호출하는 self-invocation이면 무효.
2. `lockAtMostFor`가 실제 실행시간보다 짧으면, 실행 중인데 락이 풀려 다른 인스턴스가 끼어들 수 있음 → **반드시 최장 실행시간보다 크게**.
3. Redis(qr-redis) 연결이 끊기면 락 획득 실패 → 복구가 스킵될 수 있음(안전 측 — 이중 실행보다 낫다). 로그로 가시화.

## 5. 검증

- **단위테스트는 분산락 특성상 무의미** — 대신:
  - (권장) qr-service를 **2개 인스턴스**로 로컬 기동(다른 포트) + 같은 qr-redis 공유 → 미확정 결제 만들고 → 복구가 **한 인스턴스에서만** 실행되는지 로그로 확인.
  - (대안) ShedLock 통합테스트(@SpringBootTest + 임베디드/테스트 Redis)로 동시 호출 시 1회만 실행 검증.
- 컴파일 + 기존 복구 동작 회귀.

## 6. 인수 기준

- [ ] `recoverPeriodically()`에 `@SchedulerLock` 적용, 락 저장소 = Redis(qr-redis)
- [ ] 다중 인스턴스에서 동시에 한 인스턴스만 복구 실행
- [ ] `lockAtMostFor`로 인스턴스 死 시 락 자동 해제
- [ ] 컴파일 + 회귀 통과

## 7. 이력서 문장 (완료 후)

> 결제 복구 스케줄러의 중복 실행 방어가 in-JVM 플래그뿐이라 다중 인스턴스에서 이중 복구 위험이 있던 것을, **ShedLock(Redis) 분산락**으로 전환해 스케일아웃·재배포 겹침 상황에서도 "동시에 한 인스턴스만 복구"를 보장. 인스턴스 장애 시 lockAtMostFor로 락 자동 해제까지 구성.
