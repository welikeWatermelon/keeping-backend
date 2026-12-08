---
title: 설계 결정 — PIN 토큰의 세션화
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 설계 결정 — PIN 토큰의 세션화

작성: 코드기획AI · 2026-08-23
요청 원본: [`프롬프트_코드기획이AI_2차요청.md`](./프롬프트_코드기획이AI_2차요청.md) 요청 A
측정 근거: [`docs/측정결과_부하격리/result.md`](../측정결과_부하격리/result.md) §7-4 ③

> **이 문서는 "보안을 얼마나 내주고 성능을 얼마나 얻는가"의 근거 기록이다.**
> 인프라는 이 판단을 대신할 수 없다. 사람이 §6을 읽고 승인해야 한다.

---

## 1. 왜 지금 설계로는 이득이 안 나는가

측정된 사실이다. 추정이 아니다.

```
approve p95        6,958 → 3,818 ms   (−45%)
3.5단계 PIN토큰 발급             2,573 ms   ← 새로 생김
                              ─────────
합계               6,958 → 6,391 ms   (−8%)
```

무부하 수용량은 **오히려 떨어졌다**: F0-cap 20.74 → F4-cap 19.58 건/초 (**−5.6%**).

**원인은 하나다. 토큰이 `intentPublicId` 에 바인딩돼 있다.**

```
결제 1건 = intent 1개 = 토큰 1개 = verify-token 호출 1회 = Argon2 계산 1회
```

**Argon2 호출 횟수가 그대로다.** `approve()` 안에서 하던 것을 클라이언트가 미리 하는 것으로
**위치만 바뀌었고 monolith 총 부하는 1도 안 줄었다.** 그 위에 순비용이 붙는다 —
HTTP 왕복 1회 + JWT 서명·검증 + Redis `jti` 기록. 그래서 무부하에서 순손실이 났다.

그리고 F4(전부 켬)가 F5(토큰 뺌)보다 **나쁘다**: 처리량 3.41 vs 5.04, 실패 635 vs 6.
지연은 F4가 최고인데(approve p95 1,761 ms) 실패가 5배다. **payment 서비스는 빨라졌지만
병목이 monolith 로 이동했고, 토큰 호출이 그 monolith 를 클라이언트에서 한 번 더 때린다.**

> **결론: 토큰이 재사용되지 않으면 이 설계는 성립하지 않는다.**

---

## 2. 바꾸는 것 — 한 문장

**`intentPublicId` 바인딩을 필수에서 선택으로 내리고, 바인딩이 없는 토큰(= 세션 토큰)은
"횟수 상한 + 금액 상한 + 짧은 수명 + 폐기 경로" 네 가지로 대신 방어한다.**

기존 intent 토큰은 **그대로 남긴다.** 코드 경로를 둘로 늘리지 않고, `mu`(최대 사용 횟수)
클레임의 유무로 하나의 경로가 둘 다 처리한다 — intent 토큰은 `mu` 없음 = 1회용.

### 토큰 클레임 계약

| claim | intent 토큰 (기존) | **세션 토큰 (신규)** | 검증 주체 |
|---|---|---|---|
| `iss` | `keeping-pin-token` | 동일 | qr |
| `sub` | customerId | customerId | **qr — §3-1 필수** |
| `jti` | UUID | UUID | qr (Redis) |
| `iat` / `exp` | +60초 | **+180초** | qr (jjwt) |
| `intentPublicId` | 있음 | **없음** | qr (있을 때만 대조) |
| `mu` | 없음 (=1) | **N (기본 5)** | qr (Redis INCR) |
| `amax` | 없음 (=무제한) | **건당 상한(원)** | qr (클레임만, 왕복 0) |
| `atot` | 없음 | **누적 상한(원)** | qr (Redis INCRBY) |

**`mu`·`amax`·`atot` 는 monolith 가 설정값에서 넣는다. 클라이언트가 요청으로 정하지 못한다.**
클라이언트가 상한을 정할 수 있으면 상한이 아니다.

---

## 3. 방어선 — 무엇이 무엇을 막는가

### 3-1. 🔴 `sub` 검증 — 지금 없다. 이게 제일 급하다

현재 `PaymentIntentService` 는 `pinTokenVerifier.verify(...)` 의 **반환값 customerId 를 버린다.**
지금은 intent 바인딩이 우연히 가려주고 있을 뿐이고, **사실은 지금도 뚫려 있다.**

```
[공격 시나리오 — 현재 코드에서 성립한다]
전제: 공격자가 A의 access token 을 탈취했다. A의 PIN 은 모른다.
     공격자는 자기 계정 B 와 B의 PIN 을 알고 있다.

1. B의 access token 으로 monolith 호출
   POST /customers/pin/verify-token  { pin: "B의 PIN", intentPublicId: "A의 intent" }
   → monolith 는 payment DB 를 모르므로 intent 소유를 확인할 수 없다 → 200 발급
     (sub=B, intentPublicId=A의 intent)

2. A의 access token 으로 qr 호출
   POST /payments/{A의 intent}/approve  { pinToken: 위 토큰 }

3. TX-A: intent.customerId(A) == 인증 customerId(A)          ✅ 통과
4. PinTokenVerifier: 서명 ✅ exp ✅ iss ✅ intentPublicId ✅ jti ✅
   → customerId=B 를 반환하지만 호출부가 버린다                 ✅ 통과
5. 결제 승인. A의 PIN 은 한 번도 필요하지 않았다.
```

**PIN 은 2차 인증 요소다. 아무 계정의 PIN 하나로 그 요소가 무력화된다.**

→ **세트 #40 으로 단독 분리했다.** 세션화보다 먼저 고친다.
수정은 사실상 한 줄이지만(`token.sub == 인증 customerId` 대조),
**intent 바인딩을 푸는 순간 이게 유일한 주체 방어선이 되므로** 반드시 선행해야 한다.

> 다행히 운영 노출은 없다. 인프라 권고대로 `token-enabled=false` 로 내려가기 때문이다(요청 B).
> 하지만 코드에 남아 있고 요청 A가 다시 켜려 하므로 **지금 고친다.**

### 3-2. 횟수 상한 — intent 바인딩을 대신하는 주 방어선

`mu` 클레임 + Redis `INCR pin-token:use:{jti}`. 카운트가 `mu` 를 넘으면 `PIN_TOKEN_REUSED`.

intent 토큰(`mu` 없음)은 `mu=1` 로 취급되어 **기존 SETNX 1회용과 정확히 같은 동작**이 된다.
경로가 하나로 합쳐지고 하위호환이 깨지지 않는다.

### 3-3. 금액 상한 — 탈취 피해의 절대 한도

| | 검증 비용 | 막는 것 |
|---|---|---|
| `amax` 건당 상한 | **Redis 왕복 0** (클레임 대조만) | 고액 1건 |
| `atot` 누적 상한 | Redis `INCRBY` (같은 왕복에 합침) | 소액 여러 건 |

qr 은 `ApprovePhaseAResult.getAmount()` 로 이미 금액을 알고 있다. 추가 조회가 없다.

**누적이 진짜 방어선이다.** 건당만 있으면 상한 −1원짜리를 N번 하면 그만이다.

### 3-4. 짧은 수명

세션 토큰 TTL **180초** (intent 토큰은 60초 유지). 근거: QR 스캔 → 장바구니 → 승인까지가
한 결제 세션이고, 연속 결제도 대개 3분 안이다. **길게 잡을수록 §3-6 의 구멍이 넓어진다.**

### 3-5. 폐기 경로 — ⚠️ 전제 조건이 있다

JWT 는 stateless 라 발급 후 회수가 불가능하다. 폐기하려면 **공유 상태**가 필요하다.

설계: monolith 가 **PIN 변경·로그아웃 시** `pin-token:revoke:{customerId}` 에 현재 epoch 초를
기록한다. qr 은 검증 시 이 값을 읽어 **`iat < revokedAt` 이면 거부**한다.

**왕복 비용은 0이다** — §4 의 Lua 스크립트가 use/amt/revoke 를 한 번에 처리한다.

> **🔴 전제: monolith 와 qr-service 가 같은 Redis 인스턴스를 본다.**
> 코드상 monolith 는 `SPRING_DATA_REDIS_HOST`, qr 은 `REDIS_HOST` 로 **서로 다른 환경변수**를 읽는다.
> 같은 값인지 **확인되지 않았다.** 그래서 이 검사는 `payment.pin.session-token.revocation-check`
> 플래그로 감싸고 **기본값 `false`** 로 둔다. 인프라가 Redis 공유를 확인한 뒤 켠다.
>
> **켜지 못하면 폐기 경로가 없는 것이고, 그때는 180초 TTL 이 유일한 방어선이다.**
> 그 사실을 숨기지 말고 인계 문서에 적는다.

### 3-6. 유지되지 않는 것 — 정직하게

**PIN 잠금 정책(`failed_count` / `locked_until`)은 발급 시점에만 작동한다.**

세션 토큰이 발급된 뒤 N건의 결제는 `customer_pin_auth` 를 **한 번도 읽지 않는다.**
그게 성능 이득의 정체다. 동시에 **토큰 유효 기간 동안은 계정을 잠가도 진행 중인 세션을 못 막는다**는 뜻이다.

| | intent 토큰 | 세션 토큰 |
|---|---|---|
| 결제 1건당 PIN 지식 증명 | **매번** | 세션당 1회 |
| 탈취 시 피해 범위 | 그 결제 1건 | **`mu` 건 / `atot` 원 / 180초 이내** |
| 계정 잠금의 소급 효과 | 즉시 | **없음** (폐기 경로가 대신 — §3-5) |

**이게 우리가 내주는 것이다.** `mu`·`atot`·TTL 이 그 크기를 정한다.

---

## 4. Redis 접근 — 왕복 1회를 유지한다

현재 검증은 Redis 왕복 **1회**(SETNX)다. 세 가지를 검사하면서도 **1회를 유지**해야 한다.
그러지 않으면 개선하러 갔다가 지연을 다시 늘린다.

Lua 스크립트 하나로 묶는다 (원자성도 함께 얻는다):

```lua
-- KEYS[1] = pin-token:use:{jti}
-- KEYS[2] = pin-token:amt:{jti}
-- KEYS[3] = pin-token:revoke:{customerId}
-- ARGV[1] = maxUses   ARGV[2] = amount   ARGV[3] = maxAmountTotal
-- ARGV[4] = ttlSeconds  ARGV[5] = iat(epochSec)  ARGV[6] = revocationCheck(0|1)
-- 반환: 0=OK  1=REUSED(횟수초과)  2=AMOUNT_EXCEEDED  3=REVOKED

if ARGV[6] == '1' then
  local rev = redis.call('GET', KEYS[3])
  if rev and tonumber(rev) > tonumber(ARGV[5]) then return 3 end
end

local uses = redis.call('INCR', KEYS[1])
if uses == 1 then redis.call('EXPIRE', KEYS[1], ARGV[4]) end
if uses > tonumber(ARGV[1]) then return 1 end

if tonumber(ARGV[3]) > 0 then
  local total = redis.call('INCRBY', KEYS[2], ARGV[2])
  if total == tonumber(ARGV[2]) then redis.call('EXPIRE', KEYS[2], ARGV[4]) end
  if total > tonumber(ARGV[3]) then return 2 end
end

return 0
```

**주의**: 상한 초과로 거부해도 `INCR`/`INCRBY` 는 이미 반영된다(되돌리지 않는다).
**보수적인 쪽이라 의도한 동작이다** — 실패한 시도도 예산을 소모한다.

**Redis 장애 시**: 예외가 나면 결제가 실패한다. **기존 동작과 같고 의도된 것이다**
(재사용 공격 방지가 가용성보다 우선). 대응은 `token-enabled=false` 폴백.

---

## 5. 기대 효과와 판정 기준

`mu=5` 기준, 결제 5건당 verify-token 1회 → **Argon2 호출 1/5.**

| 지표 | 지금 (F4) | 기대 |
|---|---|---|
| 결제 N건당 `verify-token` 호출 | N | **N/5** |
| 무부하 수용량 | 19.58 건/초 | **≥ 20.74** (F0-cap 이상. 미만이면 여전히 순손실) |
| 부하 하 처리량 | 3.41 건/초 | **> 5.04** (F5 초과해야 켤 이유가 있다) |

**판정은 처리량으로 한다.** p95 는 실패 모드에 오염된다(result.md §7-7).

> **이득이 확인되지 않으면 `token-enabled=false` 로 두고 코드만 남긴다.**
> 그것도 정당한 결과다. F5(알림+TX 분리)만으로 이미 처리량 +55% 를 얻었다.

---

## 6. ★ 사람이 승인해야 할 것

| # | 결정 | 기본안 | 되돌릴 수 있나 |
|---|---|---|---|
| 1 | **PIN 지식 증명을 결제 1건마다 → 세션당 1회로 내린다** | 채택 | 플래그 `false` 로 즉시 |
| 2 | `mu` (세션당 결제 건수 상한) | **5** | 설정값 |
| 3 | `amax` (건당 금액 상한) | **100,000원** | 설정값 |
| 4 | `atot` (세션 누적 금액 상한) | **300,000원** | 설정값 |
| 5 | 세션 TTL | **180초** | 설정값 |
| 6 | 폐기 경로를 못 켜도(Redis 미공유) 진행할지 | **조건부 진행** — TTL 이 유일 방어선임을 인계에 명시 | – |

**1번이 본질이다.** 나머지는 그 크기를 정하는 손잡이다.

기본값은 **보수적으로** 잡았다 — `mu=5` × `amax=10만` 이면 이론상 50만원이지만
`atot=30만` 이 실질 상한이다. 3분 안에, 한 고객이, 30만원. 그게 토큰 하나가 유출됐을 때의 최대 피해다.

**더 공격적으로 잡을수록 Argon2 절감폭이 커진다.** 이건 사람이 정할 문제다.

## 관련 문서

- [[overview]] — PIN 토큰 세션화가 JWT 아키텍처 확장
