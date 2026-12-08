---
title: qr-service RestTemplate 커넥션 풀 — 학습 · 진단 · 적용안
tags: [qr-service]
created: 2026-12-04
updated: 2026-12-04
---

# qr-service RestTemplate 커넥션 풀 — 학습 · 진단 · 적용안

> 대상: qr-service `RestTemplateConfig` (Spring Boot 3.5.5 / Java 17)
> 범위: RestTemplate 커넥션 풀만. 서킷브레이커는 별도.
> 원칙: 결제 서비스 → 계획·근거 먼저, 기존 타임아웃 동작 보존.

> **[최종 구현 안내]** 이 문서는 풀 개념을 RestTemplate 기준으로 설명한다. 실제 적용은 한 걸음 더 나아가
> **RestTemplate → RestClient(동기, 최신)로 전환하면서 동일한 풀을 적용**했다. 풀은 RestTemplate/RestClient
> 공통의 `ClientHttpRequestFactory`(=HttpComponents/Apache HttpClient5) 레벨이라 개념·값은 그대로 유효하다.
> 실제 코드: `config/RestClientConfig.java`(풀링된 RestClient 3종), ACL 5종 + CacheWarming/Slack은 RestClient 문법으로 전환.
> 아래 §4 코드 블록은 "RestTemplate 버전"으로 남겨 두되, 적용본은 `RestClientConfig.java`를 참고.

---

## 0. 한 줄 요약

지금 3종 RestTemplate은 풀이 없어서 **호출마다 새 TCP 연결을 맺고 끊는다.** 결제 트래픽에서 이건 지연 증가 + `TIME_WAIT` 소켓 누적 + 최악의 경우 **로컬 포트 고갈**로 이어진다. Apache HttpClient5의 `PoolingHttpClientConnectionManager`를 붙이면 **연결을 재사용**해서 이 문제를 없앤다. 타임아웃 설정은 건드리지 않고 그대로 보존한다.

---

## 0.5 기초 개념 — 그래서 RestTemplate이 뭔데?

이 절은 "RestTemplate / HTTP 클라이언트 / ACL / MSA 서비스 간 호출"이 처음인 사람을 위한 기초다. 이미 아는 부분은 건너뛰어도 된다.

### (1) MSA에서 "서비스가 서비스를 부른다"는 게 뭔가

우리 시스템(keeping)은 하나의 거대한 앱이 아니라 **여러 개의 작은 서버(서비스)** 로 쪼개져 있다 — `qr-service`(QR결제), `monolith`(고객/메뉴/매장/지갑 등) 식으로. 결제 한 건을 처리하려면 `qr-service`가 자기 혼자 다 못 하고 **`monolith`에게 "이 고객 PIN 맞아?", "이 매장 정보 줘", "돈 빼줘" 라고 물어봐야** 한다.

문제는 이 둘이 **서로 다른 프로세스(다른 서버)** 라는 점이다. 같은 앱 안에서 메서드 부르듯 `monolith.verifyPin()` 이렇게 직접 못 부른다. 대신 **네트워크 너머로 HTTP 요청을 보내야** 한다:

```
qr-service ──HTTP 요청 (GET/POST)──▶ monolith
           ◀──HTTP 응답 (JSON)─────
```

이 "HTTP로 다른 서버를 부르는 행위"를 자바 코드로 해주는 도구가 **HTTP 클라이언트**이고, 그중 하나가 **RestTemplate**이다.

### (2) RestTemplate = 스프링이 주는 "동기식 HTTP 클라이언트"

**RestTemplate**은 스프링이 제공하는 클래스로, **HTTP 요청을 자바 메서드 호출처럼 쉽게** 만들어 준다. 우리가 직접 소켓 열고 바이트 쓰고 응답 파싱하는 저수준 작업을 다 감춰 준다.

```java
// "monolith에 GET 요청 보내고, 응답 JSON을 CustomerResponse 객체로 받아줘"
ResponseEntity<CustomerResponse> res =
    restTemplate.exchange(url, HttpMethod.GET, entity, CustomerResponse.class);
```

특징 두 가지만 기억하면 된다:

- **동기(blocking)**: `exchange()`를 부르면 **응답이 올 때까지 그 스레드는 멈춰서 기다린다.** 그래서 "이 호출이 5초 걸리면 이 스레드 5초 묶임" → 타임아웃과 커넥션 풀이 중요한 이유가 여기서 나온다.
- **그 아래에 실제 연결 담당(ClientHttpRequestFactory)이 따로 있다** → 바로 다음 1장의 주제. 풀을 붙이는 지점도 여기다.

### (3) 비슷한 개념들 — RestTemplate의 친척들

| 도구 | 한 줄 설명 | 우리와의 관계 |
|---|---|---|
| **RestTemplate** | 스프링의 **동기** HTTP 클라이언트. 전통적이고 단순 | **우리가 쓰는 것** |
| **WebClient** | 스프링의 **비동기/논블로킹** HTTP 클라이언트(WebFlux). 고동시성에 유리하지만 학습곡선 ↑ | RestTemplate의 "후속". 스프링은 신규엔 이걸 권장하지만, 우리는 동기 모델 + 풀로 충분 |
| **RestClient** | 스프링 6.1+의 **동기**인데 WebClient 같은 모던 문법 | RestTemplate의 현대적 대안. 내부적으로 같은 ClientHttpRequestFactory 사용 → **이 문서의 풀 개념 그대로 적용됨** |
| **FeignClient** (OpenFeign) | "인터페이스만 선언하면 구현을 자동 생성"하는 **선언형** HTTP 클라이언트 | 내부적으론 결국 같은 HTTP 호출. ACL 클라이언트를 더 간결하게 쓸 때의 선택지 |
| **HttpURLConnection** | JDK 내장 **저수준** 클라이언트 | RestTemplate 기본 factory가 이걸 씀(= 풀 없음). 우리가 벗어나려는 대상 |
| **Apache HttpClient5** | 아파치의 **본격 HTTP 클라이언트 라이브러리**(풀·재시도·세밀한 설정) | **우리가 풀을 위해 갈아끼울 엔진** |

> 핵심: RestTemplate / RestClient / WebClient는 다 "HTTP를 어떻게 호출할지"의 **상위 문법**이고, "연결을 어떻게 맺고 재사용할지"는 그 아래 **엔진(Apache HttpClient5 등)** 이 담당한다. 이 문서가 다루는 **커넥션 풀은 그 엔진 레벨의 이야기**다.

### (4) 자주 나오는 용어 미니 사전

- **ACL (Anti-Corruption Layer, 부패 방지 계층)**: 다른 서비스(monolith)의 모델·표현이 우리 도메인으로 그대로 새어 들어오지 못하게 막는 **번역/방어 계층**. 우리의 `CustomerClient`, `WalletClient` 등이 ACL이다. "외부 호출을 한 군데로 모아 우리 식으로 변환"하는 역할.
- **HTTP 클라이언트**: 다른 서버에 HTTP 요청을 보내고 응답을 받는 코드/라이브러리. (브라우저가 사람용 클라이언트라면, 이건 서버용 클라이언트)
- **소켓 / TCP**: 두 컴퓨터가 데이터를 주고받기 위해 맺는 네트워크 통로. HTTP는 이 TCP 연결 위에서 동작한다.
- **핸드셰이크**: TCP 연결을 새로 맺을 때 주고받는 인사 절차(SYN→SYN/ACK→ACK). 연결마다 한 번씩 비용이 든다.
- **keep-alive**: 한 번 맺은 TCP 연결을 응답 후 바로 닫지 않고 **다음 요청에 재사용**하는 것. 커넥션 풀이 노리는 효과.
- **커넥션 풀**: 미리 맺어둔 연결들을 모아두고 **빌려주고 반납받는 창고**. 매번 새로 맺는 대신 재사용.
- **route(라우트)**: HttpClient에서 연결을 묶는 단위 = **scheme + host + port** (예: `http://monolith:8080`). 같은 목적지면 같은 route.

이제 이 토대 위에서, "RestTemplate 아래의 연결 담당이 누구이고 거기에 풀을 어떻게 붙이는가"를 본다.

---

## 1. 개념 (초보자 눈높이)

### 1-1. RestTemplate은 혼자 일하지 않는다 — 아래에 ClientHttpRequestFactory가 있다

```
RestTemplate                ← "GET 해와", "POST 보내" 같은 고수준 API
   │  exchange() / getForObject() ...
   ▼
ClientHttpRequestFactory    ← 실제로 "연결을 어떻게 만들지"를 담당
   │  createRequest()
   ▼
실제 HTTP 연결 (소켓)         ← TCP 핸드셰이크, 바이트 송수신
```

RestTemplate은 "무엇을 보낼지"만 알고, **"연결을 어떻게 맺고 관리할지"는 그 아래 `ClientHttpRequestFactory`에 위임**한다. 그래서 **풀을 쓰느냐 마느냐는 RestTemplate이 아니라 이 factory를 무엇으로 꽂느냐로 결정된다.**

### 1-2. 기본값 SimpleClientHttpRequestFactory에는 풀이 없다

`RestTemplateBuilder`로 그냥 build하면 factory는 **`SimpleClientHttpRequestFactory`** 다. 이건 JDK 내장 `HttpURLConnection`을 쓰는데, **커넥션 풀 개념이 없다.** 즉:

- 호출할 때마다 **새 TCP 연결**을 연다 (3-way handshake: SYN → SYN/ACK → ACK).
- 응답을 받으면 그 연결을 **닫는다.**
- 다음 호출은 또 처음부터 새 연결.

> 우리 코드 현황: `RestTemplateConfig`의 3종 모두 `builder...build()` → **전부 SimpleClientHttpRequestFactory** → 풀 없음.

### 1-3. 풀이 없으면 생기는 3가지 문제

**(가) 매 호출 핸드셰이크 비용**
TCP 3-way handshake는 최소 1 RTT가 그냥 날아간다. 내부망이라 RTT가 작아도, 호출 수가 많으면 누적 지연이 된다. (HTTPS면 TLS 핸드셰이크까지 추가돼 더 비싸다.)

**(나) TIME_WAIT 소켓 누적**
TCP 연결을 **먼저 닫는 쪽**(여기선 클라이언트=qr-service)은 연결을 닫은 뒤 소켓을 바로 없애지 못하고 **`TIME_WAIT` 상태로 보통 60초간 붙잡고 있어야 한다** (늦게 도착한 패킷이 다음 연결을 오염시키지 않도록 하는 TCP 규칙). 호출마다 연결을 닫으니 `TIME_WAIT` 소켓이 계속 쌓인다.

```
정상 호출 1건 = 연결 1개 생성 → 사용 → 종료 → TIME_WAIT 60초 점유
50 TPS × 평균 5회 호출 = 250 연결/초 생성·종료
→ 매초 250개씩 TIME_WAIT 진입, 60초간 체류 → 최대 약 15,000개 TIME_WAIT 소켓 상시 점유
```

**(다) 고부하 시 로컬 포트 고갈 (ephemeral port exhaustion)**
아웃바운드 연결은 **클라이언트 쪽 임시 포트(ephemeral port)** 를 하나씩 소비한다. 리눅스 기본 범위는 보통 `32768~60999`로 **약 28,000개**. 같은 목적지(monolith 한 대)로 계속 새 연결을 열면 `(출발IP, 출발포트, 도착IP, 도착포트)` 4-tuple에서 출발포트만 바뀌며 빠르게 소진된다. `TIME_WAIT`가 포트를 점유하는 동안엔 재사용도 막힌다. 포트가 마르면:

```
java.net.BindException: Address already in use (또는 Cannot assign requested address)
```

→ **새 결제 호출이 연결 자체를 못 맺어 실패**한다. 평소엔 멀쩡하다가 트래픽 몰릴 때 한꺼번에 터지는, 진단하기 까다로운 장애다.

### 1-4. Apache HttpClient5 + PoolingHttpClientConnectionManager = 연결 재사용

풀을 쓰면 그림이 바뀐다:

```
호출 끝 → 연결을 닫지 않고 풀에 "반납" → 다음 호출이 그 연결을 "재사용" (keep-alive)
```

- 핸드셰이크는 처음 한 번만. 이후엔 이미 열린 연결을 빌려 쓴다. → **(가) 지연 감소**
- 연결을 닫지 않으니 `TIME_WAIT`이 거의 안 생긴다. → **(나) 해결**
- 소수의 연결을 돌려쓰니 포트를 폭발적으로 쓰지 않는다. → **(다) 해결**

대신 "연결을 몇 개까지 열어두고 / 어떻게 빌려주고 / 죽은 연결은 어떻게 걸러낼지"를 정해야 하는데, 그게 풀 파라미터다.

### 1-5. 풀 파라미터 의미 (안 잡으면 뭐가 터지나)

| 파라미터 | 의미 | 안 잡거나 잘못 잡으면 |
|---|---|---|
| **maxTotal** | 이 풀이 유지하는 **전체** 연결 수 상한 | 너무 작으면 전체 동시 호출이 병목. 너무 크면 메모리·서버 부담 |
| **maxPerRoute** (maxConnPerRoute) | **route(=scheme+host+port) 하나당** 연결 상한 | HttpClient5 **기본값이 고작 5**. 안 올리면 같은 호스트로 6번째 동시 호출부터 줄 서서 대기 → 사실상 풀이 병목 |
| **connectionRequestTimeout** | 풀에서 **빈 연결을 못 빌릴 때 대기하는 한도** | 무한정(기본)이면 풀 고갈 시 스레드가 **무한 블로킹** → connect/read 타임아웃이 의미 없어짐. 결제에선 치명적 |
| **validateAfterInactivity** | 일정 시간 **유휴였던 연결은 빌려주기 전 살아있는지 검사** | 안 잡으면 서버/LB가 이미 끊은 "죽은 연결"을 재사용 → `NoHttpResponseException` 등 간헐 실패 |
| **evictIdleConnections** | 유휴 연결을 백그라운드로 **주기적으로 정리** | 안 잡으면 안 쓰는 연결을 계속 붙잡아 자원 낭비 + 서버가 끊은 좀비 연결 잔존 |
| **timeToLive** | 연결의 **최대 수명**(나이가 차면 폐기) | 안 잡으면 LB 뒤 서버 교체·DNS 변경을 오래된 연결이 못 따라감 |

> **핵심 직관:** `maxPerRoute`가 "한 목적지로 동시에 몇 줄까지 깔지"이고, `connectionRequestTimeout`이 "줄이 다 찼을 때 얼마나 기다릴지"다. **이 둘이 풀의 실질 처리량과 실패 모드를 결정한다.**

---

## 2. 현황 진단 — 우리 코드에서 이게 왜 결제 리스크인가

### 2-1. 확인된 사실 (실제 코드 기준)

- `RestTemplateConfig`: read / write / recovery 3종 모두 `RestTemplateBuilder.build()` → **SimpleClientHttpRequestFactory(풀 없음)**. 타임아웃 3종(3s/5s, 2s/3s, 5s/10s)은 잘 분리돼 있음 — **강점**.
- ACL 클라이언트 5종(Customer / Menu / Store / Wallet / Notification)이 **전부 `${monolith.url}` 한 호스트**를 호출. → HttpClient 기준 **거의 모든 트래픽이 단일 route**.
- 별도 route는 Slack 웹훅(`SlackAlertService`, primary `restTemplate` 사용) 정도.
- 결제당 fan-out(코드 확인):
  - `initiate`: read **3회** (Menu 조회 + Store 조회 + 고객 알림)
  - `approve`: read **4회** (PIN검증 + Store조회 + 점주알림 + 고객알림) + **write 1회**(capture)
  - `recovery`: 백그라운드 스케줄러(`@Scheduled` 10초 주기)에서 recovery 템플릿 사용
- Tomcat 처리 스레드: yml 미설정 → **Spring Boot 기본 200**.

### 2-2. 리스크

1. **결제 한 건이 최대 5개의 새 TCP 연결을 생성·폐기**한다(approve 기준). 호출 수 대비 `TIME_WAIT` 소켓이 곱절로 쌓인다.
2. **모든 호출이 monolith 단일 route로 몰린다.** 부하가 한 목적지에 집중돼 포트·소켓 압박이 한 곳에서 터진다.
3. write 템플릿은 **fail-fast(2s/3s)** 인데, 연결 자체를 매번 새로 맺느라 핸드셰이크 지연이 더해지면 fail-fast 설계 의도가 흐려진다.
4. 데모(~50 TPS)에선 당장 안 터질 수 있지만, **부하테스트·피크에서 포트 고갈로 간헐 `BindException`** 이 날 수 있고, 이건 재현·진단이 어렵다.

### 2-3. 진단에서 나온 설계 포인트 — "단일 route"

흔한 오해: "호출 대상 서비스가 5개(Customer/Menu/Store/Wallet/Notification)니까 route도 5개, maxPerRoute를 작게 잡고 maxTotal로 합치면 된다."
**실제로는 5개가 전부 monolith 한 호스트** → route는 **1개(monolith) + 1개(slack)**. 그래서:

> **maxPerRoute(monolith)가 사실상 전체 아웃바운드 처리량을 좌우한다.** maxPerRoute를 작게 잡으면 maxTotal이 아무리 커도 monolith 호출이 줄 서서 막힌다. → maxPerRoute ≈ maxTotal로 가야 한다.

---

## 3. 풀 적용안 (값 + 근거)

### 3-1. 공유 vs 분리 — **분리(벌크헤드)** 채택

3종 RestTemplate은 모두 monolith 단일 route를 치지만, 성격이 다르다:

- **read**: 조회/알림. 양 많고 지연 민감도 중간.
- **write**: capture(돈 빠지는 작업). **fail-fast**. 절대 다른 트래픽 때문에 연결 대기로 막히면 안 됨.
- **recovery**: 백그라운드 스케줄러. 느려도 됨(10초 타임아웃). 양 적음.

이걸 **하나의 공유 풀**에 넣으면, recovery가 느린 연결을 오래 점유하거나 read 폭주가 풀을 비울 때 **write(capture)가 connection 대기에 걸릴 수 있다.** 결제 캡처가 "돈은 빠졌는데 연결 못 빌려서 대기"하는 상황은 피해야 한다.
→ **풀(ConnectionManager)을 3종 분리**해서 **벌크헤드(격벽)** 로 서로 간섭을 차단한다. 트레이드오프는 유휴 연결이 다소 늘어나는 것인데, 결제 안정성 우선이라 수용.

> 단순함을 원하면 read+write 공유 / recovery 분리도 가능. 다만 write 격리 이점이 약해진다. 여기선 결제 보호를 우선해 **3종 분리**를 권장.

### 3-2. 산정 — 동시성 추정 (Little's law)

`동시 인플라이트 = TPS × 평균 응답시간`. 평균 응답시간은 미측정 → 보수적으로 넓게 잡는다.

- 데모 피크 **50 TPS**, 평균 응답 가정 **150ms** → 인플라이트 결제 ≈ `50 × 0.15 = 7.5건`.
- 한 결제 안의 ACL 호출은 **순차** → 어느 순간 monolith로 나가는 동시 연결 ≈ 인플라이트 수 ≈ **8개 수준**.
- 버스트·응답 지연(최대 300ms+) 여유 ×3~6 → **maxPerRoute 50이면 충분히 안전.**
- 상한은 Tomcat 스레드(200)를 넘을 이유가 없다. 아웃바운드는 인플라이트(≤스레드)보다 많을 수 없으므로 50은 안전한 천장.

### 3-3. 권장 값

| 풀 | maxPerRoute | maxTotal | connectionRequestTimeout | connect / read(socket) | 근거 |
|---|---|---|---|---|---|
| **read** | 50 | 60 | **2000ms** | 3s / 5s (기존 유지) | monolith 단일 route라 perRoute가 천장. +10은 slack route 몫. CRT는 connect(3s)보다 짧게 둬서 풀 고갈 시 적당히 빨리 실패 |
| **write** | 30 | 30 | **500ms** | 2s / 3s (기존 유지) | capture는 approve당 1회뿐이라 perRoute 30이면 50 TPS 여유. **fail-fast 철학 → CRT 500ms**: 풀 없으면 길게 기다리지 말고 UNCERTAIN으로 빠지는 게 낫다 |
| **recovery** | 10 | 10 | **2000ms** | 5s / 10s (기존 유지) | 백그라운드 스케줄러·저volume. 느려도 되니 CRT 여유. read/write 풀과 분리돼 간섭 없음 |

공통: `validateAfterInactivity = 5s`, `evictIdleConnections = 30s`, `timeToLive = 5min`.

**connectionRequestTimeout을 기존 타임아웃 체계와 정합** — 핵심은 "CRT는 해당 템플릿의 connectTimeout보다 짧거나 비슷하게" 둔다는 것:
- read: connect 3s ≥ CRT 2s
- write: fail-fast 2s/3s → CRT 500ms로 가장 공격적 (대기보다 빠른 실패 우선)
- recovery: connect 5s ≥ CRT 2s

이렇게 하면 "풀에서 연결 빌리는 대기"가 "연결을 맺는 대기"보다 오래 걸려서 전체 타임아웃 예산을 망치는 일이 없다.

### 3-4. 의존성 추가 (build.gradle)

Spring Boot 3.5.5는 httpclient5 버전을 관리하므로 **버전 명시 불필요**:

```gradle
implementation 'org.apache.httpcomponents.client5:httpclient5'
```

### 3-5. yml 파라미터 (application.yml에 추가)

기존 타임아웃 블록은 그대로 두고, 풀 설정만 추가:

```yaml
rest-template-pool:
  read:
    max-per-route: 50
    max-total: 60
    connection-request-timeout: 2000
  write:
    max-per-route: 30
    max-total: 30
    connection-request-timeout: 500
  recovery:
    max-per-route: 10
    max-total: 10
    connection-request-timeout: 2000
  validate-after-inactivity: 5000   # ms
  evict-idle: 30000                  # ms
  time-to-live: 300000               # ms (5분)
```

---

## 4. RestTemplateConfig 변경안 (diff)

> 핵심: 각 RestTemplate을 `HttpComponentsClientHttpRequestFactory(전용 PoolingHttpClientConnectionManager)` 위에 올린다. **타임아웃은 풀 쪽(ConnectionConfig socketTimeout + RequestConfig responseTimeout/connectTimeout)에 그대로 이식**해 기존 동작을 보존한다.

### 4-1. 변경 후 전체 파일 (그대로 교체 가능)

```java
package com.ssafy.keeping.qr.config;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * 용도별 타임아웃 3종 + 각 용도 전용 커넥션 풀(벌크헤드).
 *
 * 모든 ACL 호출이 monolith 단일 호스트(=단일 route)로 가므로
 * maxPerRoute가 사실상 전체 처리량을 좌우한다 → maxPerRoute ≈ maxTotal.
 *
 * 타임아웃은 풀(ConnectionConfig.socketTimeout / RequestConfig)에 이식해
 * 기존 동작(connect/read)을 그대로 보존한다.
 */
@Configuration
public class RestTemplateConfig {

    // --- 기존 타임아웃 (변경 없음) ---
    @Value("${rest-template.connect-timeout:3000}")            private int connectTimeout;
    @Value("${rest-template.read-timeout:5000}")               private int readTimeout;
    @Value("${rest-template-write.connect-timeout:2000}")      private int writeConnectTimeout;
    @Value("${rest-template-write.read-timeout:3000}")         private int writeReadTimeout;
    @Value("${rest-template-recovery.connect-timeout:5000}")   private int recoveryConnectTimeout;
    @Value("${rest-template-recovery.read-timeout:10000}")     private int recoveryReadTimeout;

    // --- 풀: read ---
    @Value("${rest-template-pool.read.max-per-route:50}")             private int readMaxPerRoute;
    @Value("${rest-template-pool.read.max-total:60}")                 private int readMaxTotal;
    @Value("${rest-template-pool.read.connection-request-timeout:2000}") private int readCrt;

    // --- 풀: write ---
    @Value("${rest-template-pool.write.max-per-route:30}")            private int writeMaxPerRoute;
    @Value("${rest-template-pool.write.max-total:30}")               private int writeMaxTotal;
    @Value("${rest-template-pool.write.connection-request-timeout:500}") private int writeCrt;

    // --- 풀: recovery ---
    @Value("${rest-template-pool.recovery.max-per-route:10}")         private int recoveryMaxPerRoute;
    @Value("${rest-template-pool.recovery.max-total:10}")            private int recoveryMaxTotal;
    @Value("${rest-template-pool.recovery.connection-request-timeout:2000}") private int recoveryCrt;

    // --- 풀 공통 ---
    @Value("${rest-template-pool.validate-after-inactivity:5000}") private int validateAfterInactivity;
    @Value("${rest-template-pool.evict-idle:30000}")               private int evictIdle;
    @Value("${rest-template-pool.time-to-live:300000}")            private int timeToLive;

    /**
     * 용도별 전용 풀 위에 RestTemplate을 만든다.
     * @param connectMs  연결 수립 타임아웃 (기존 connect-timeout)
     * @param readMs     소켓/응답 타임아웃 (기존 read-timeout)
     * @param crtMs      풀에서 연결 빌리기 대기 한도 (connectionRequestTimeout)
     */
    private RestTemplate build(int connectMs, int readMs, int crtMs, int maxPerRoute, int maxTotal) {
        // 1) 풀(ConnectionManager): route당/전체 연결 상한 + 죽은 연결 검증 + 연결 타임아웃 + socket(read) 타임아웃
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(connectMs))
                .setSocketTimeout(Timeout.ofMilliseconds(readMs))      // ← 기존 read-timeout 보존
                .setValidateAfterInactivity(TimeValue.ofMilliseconds(validateAfterInactivity))
                .setTimeToLive(TimeValue.ofMilliseconds(timeToLive))
                .build();

        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnPerRoute(maxPerRoute)
                .setMaxConnTotal(maxTotal)
                .setDefaultConnectionConfig(connectionConfig)
                .build();

        // 2) 요청 단위: 풀 대기 한도 + 응답 타임아웃(read와 동일하게 이중 안전망)
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(crtMs))
                .setResponseTimeout(Timeout.ofMilliseconds(readMs))   // ← read-timeout 보존
                .build();

        CloseableHttpClient client = HttpClients.custom()
                .setConnectionManager(cm)
                .setDefaultRequestConfig(requestConfig)
                .evictIdleConnections(TimeValue.ofMilliseconds(evictIdle))
                .evictExpiredConnections()
                .build();

        return new RestTemplate(new HttpComponentsClientHttpRequestFactory(client));
    }

    /** 기본 RestTemplate - 읽기 작업용 (connect 3s / read 5s) + read 풀 */
    @Bean
    @Primary
    public RestTemplate restTemplate() {
        return build(connectTimeout, readTimeout, readCrt, readMaxPerRoute, readMaxTotal);
    }

    /** 쓰기 작업용 - Fail-Fast (2s/3s) + write 전용 풀(격리), CRT 500ms */
    @Bean("writeRestTemplate")
    public RestTemplate writeRestTemplate() {
        return build(writeConnectTimeout, writeReadTimeout, writeCrt, writeMaxPerRoute, writeMaxTotal);
    }

    /** 복구 작업용 - 여유 타임아웃 (5s/10s) + recovery 전용 풀(격리) */
    @Bean("recoveryRestTemplate")
    public RestTemplate recoveryRestTemplate() {
        return build(recoveryConnectTimeout, recoveryReadTimeout, recoveryCrt, recoveryMaxPerRoute, recoveryMaxTotal);
    }
}
```

### 4-2. 무엇이 바뀌고 무엇이 유지되나 (diff 관점)

```diff
- import org.springframework.boot.web.client.RestTemplateBuilder;
+ import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager...;
+ import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;

- public RestTemplate restTemplate(RestTemplateBuilder builder) {
-     return builder
-             .setConnectTimeout(Duration.ofMillis(connectTimeout))
-             .setReadTimeout(Duration.ofMillis(readTimeout))
-             .build();                       // ← SimpleClientHttpRequestFactory (풀 없음)
- }
+ public RestTemplate restTemplate() {
+     return build(connectTimeout, readTimeout, readCrt, readMaxPerRoute, readMaxTotal);
+ }                                           // ← HttpComponents + Pooling (풀 있음)
```

**유지되는 것 (호환성):**
- Bean 이름·타입 동일: `restTemplate`(@Primary), `writeRestTemplate`, `recoveryRestTemplate`. → ACL 클라이언트들의 `@Qualifier` 주입 코드 **수정 불필요**.
- connect/read 타임아웃 값 동일(3s/5s, 2s/3s, 5s/10s). socketTimeout + responseTimeout 양쪽에 이식해 기존 read 타임아웃 동작 보존.
- 3종 분리 유지 → write fail-fast 의도 강화.

**주의:** Bean 메서드 시그니처에서 `RestTemplateBuilder` 파라미터를 뺐다(이제 직접 factory를 만들기 때문). 다른 곳에서 이 config의 메서드를 직접 호출하지 않으므로 영향 없음.

---

## 4-3. 풀의 단점과 커버 방법 (왜 "장점만"이 아닌가)

풀은 반복 호출에 거의 항상 이득이지만 공짜가 아니다. 각 단점을 우리 설정으로 어떻게 막는지:

| 단점 | 무엇이 문제 | 우리 커버 방법 |
|---|---|---|
| **유휴 연결이 자원 점유** | 안 쓰는 연결도 소켓·FD·메모리를 잡음(양쪽 서버) | `evictIdleConnections=30s`로 유휴 연결 주기적 회수 + `timeToLive=5min`로 최대 수명 제한. 풀 크기를 동시성 추정(≈8)에 맞춰 과대하게 안 잡음(read 50/write 30/recovery 10) |
| **죽은 연결 재사용** | 서버/LB가 끊은 좀비 연결을 빌려주면 `NoHttpResponseException` 등 간헐 실패 | `validateAfterInactivity=5s`(5초 이상 유휴면 빌려주기 전 검증) + `evictExpiredConnections()` |
| **오설정 시 오히려 악화** | maxPerRoute 과소 + CRT 무한 → 풀 고갈 시 무한 블로킹(타임아웃 무력화) | **CRT를 반드시 유한값**으로(read 2s/write 0.5s/recovery 2s) + maxPerRoute를 단일 route 천장으로 산정. write는 fail-fast 0.5s |
| **목표 서버 과부하** | 풀이 너무 크면 monolith로 동시 연결이 폭주 | maxTotal을 Tomcat 스레드(200) 이하·동시성 추정 기반으로 제한 |
| **일회성 호출엔 이점 적음** | 재사용할 일이 없으면 풀 의미 약함 | 우리 호출은 결제마다 반복되는 ACL 호출 → 재사용 효과 큼(해당 없음) |
| **모델 불일치(블로킹 위에 얹음)** | 동기 RestTemplate은 풀이 있어도 스레드는 여전히 묶임 | 이번 범위는 동기 유지 + 풀 보강. 비동기는 별도(WebClient) 의사결정 |

**핵심**: 단점 대부분은 "검증(validate/evict) + 유한 CRT + 보수적 사이징"으로 막힌다. 이 셋이 빠지면 풀이 오히려 독이 될 수 있으므로 §3-3 값에 모두 포함했다.

---

## 4-4. 검증 (적용 전후 측정 — 포트폴리오용)

"풀 적용함"보다 **"전후를 숫자로 비교함"**이 훨씬 강한 근거. 아래 절차로 측정한다.

### 측정 지표

```bash
# 1) TIME_WAIT 소켓 수 (부하 중 반복 측정)
ss -tan state time-wait | wc -l

# 2) monolith 목적지(:8080)로 가는 연결 상태별 집계
ss -tan | awk '$5 ~ /:8080$/ {print $1}' | sort | uniq -c

# 3) 전체 소켓 요약
ss -s

# 4) (선택) 임시 포트 범위 — 좁히면 고갈 재현 쉬움
cat /proc/sys/net/ipv4/ip_local_port_range
```

### 실험 시나리오

1. **대상 서버 준비**: 진짜 monolith 또는 **스텁(WireMock 등)**을 `monolith.url` 자리에 띄움. 부하테스트엔 스텁이 깔끔(200만 응답).
2. **부하 생성**: k6/JMeter/Gatling으로 목표 TPS(예: 50)로 결제 플로우 호출.
3. **풀 OFF**(현재 코드) 상태로 측정: TIME_WAIT 수 / p99 지연 / 연결 에러(`BindException`).
4. **풀 ON**(적용 후) 동일 부하로 재측정.
5. 비교표 작성.

> 두 서버 필요: "부르는 쪽(qr-service)" + "불려가는 쪽(monolith 또는 스텁)". TIME_WAIT는 부르는 쪽에서 `ss`로 관찰.

### 전후 비교표 양식

| 지표 | 풀 OFF | 풀 ON | 개선 |
|---|---|---|---|
| TIME_WAIT 소켓 수(피크) | (측정) | (측정) | ↓ |
| p99 지연(ms) | | | ↓ |
| 연결 에러 수 | | | ↓ |
| 동시 연결 수(:8080) | 호출량만큼 | ≤ maxPerRoute | 재사용 확인 |

### 현실 체크 (데모 ~50 TPS)

- 50 TPS에선 **실제 포트 고갈(28,000 소켓)까지는 잘 안 감.** 고갈을 *시연*하려면 TPS를 크게 높이거나 `ip_local_port_range`를 좁혀 강제.
- 고갈까진 안 가도 **TIME_WAIT 감소·p99 개선·동시 연결 상한 확인**은 50 TPS에서도 측정됨 → "메커니즘 이해 + 정량 검증" 스토리로 충분.
- 이력서 문구 예: *"부하테스트로 풀 전후 TIME_WAIT N→M, p99 X→Y ms 개선 측정·검증."*

---

## 5. 풀 적용 전 / 후 의미

| 구분 | 적용 전 (SimpleClientHttpRequestFactory) | 적용 후 (Pooling HttpClient5) |
|---|---|---|
| 연결 | 호출마다 새로 맺고 끊음 | 연결 재사용(keep-alive) |
| 핸드셰이크 | 매번 TCP(+TLS) handshake | 최초 1회, 이후 생략 |
| TIME_WAIT | 호출량만큼 누적 | 거의 없음 |
| 포트 | 고부하 시 고갈 위험 | 소수 연결로 재사용, 안전 |
| 풀 고갈 시 동작 | (개념 없음) | connectionRequestTimeout으로 제어된 실패 |
| 죽은 연결 | 재사용하다 간헐 실패 | validateAfterInactivity + evict로 차단 |
| 격리 | 없음 | read/write/recovery 풀 분리(벌크헤드) |

---

## 6. 적용 순서 (결제 서비스 안전 절차)

1. `build.gradle`에 httpclient5 추가 → 빌드 확인.
2. `RestTemplateConfig` 교체 + `application.yml` 풀 블록 추가.
3. 로컬/스테이지에서 기동 후 기존 결제 플로우(initiate→approve→capture, recovery) 정상 동작 확인.
4. actuator/마이크로미터로 풀 메트릭 노출(`httpcomponents` 또는 커스텀 게이지)해 maxPerRoute 점유율 관찰.
5. 부하테스트로 `TIME_WAIT` 감소·포트 사용 안정·p99 개선 확인 후 값 미세조정.

---

## 7. 이력서 문구

- **국문**: "결제 ACL 호출용 RestTemplate에 용도별(read/write/recovery) 타임아웃 분리에 더해 Apache HttpClient5 커넥션 풀을 적용. 모든 호출이 단일 monolith route로 향하는 구조를 진단해 maxPerRoute를 천장으로 산정하고, write 경로는 별도 풀로 격리(벌크헤드)·fail-fast(connectionRequestTimeout 500ms)로 구성. 매 호출 새 연결로 인한 TIME_WAIT 누적·포트 고갈 위험을 제거하고 연결 재사용으로 핸드셰이크 비용을 절감."

- **한 줄 요약**: "용도별 타임아웃 분리 + 커넥션 풀(maxPerRoute)로 연결 재사용·포트 고갈 방지, write 경로 벌크헤드 격리."

- **영문**: "Hardened payment ACL clients by adding Apache HttpClient5 connection pooling on top of purpose-split (read/write/recovery) timeouts; diagnosed that all calls hit a single monolith route and sized maxPerRoute as the real throughput cap, isolating the write path in its own fail-fast pool (bulkhead). Eliminated per-call TCP churn (TIME_WAIT buildup, ephemeral-port exhaustion) and cut handshake overhead via connection reuse."

## 관련 문서

- [[resilience]] — 커넥션풀이 복원력 설계의 핵심 구성요소
- [[http-client-study-notes]] — 커넥션풀 설계와 HTTP 클라이언트 학습
- [[loadtest-e2e-howto]] — 커넥션풀 설계의 E2E 부하테스트 검증
- [[학습_커넥션풀_적용정리]] — 커넥션풀 설계와 적용 학습 정리
