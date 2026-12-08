---
title: QR 결제 시스템 면접 질문 & 답변
tags: [아카이브, 포트폴리오]
created: 2026-12-06
updated: 2026-12-06
---

# QR 결제 시스템 면접 질문 & 답변

---

## Q1. QR 결제 시스템의 전체 흐름을 설명해주세요.

### 답변:

QR 결제는 5단계로 진행됩니다.

```
1단계: 고객이 앱에서 QR 생성 (10초 유효)
2단계: 점주가 고객 QR 스캔 → 세션 토큰 발급 (3분 유효)
3단계: 점주가 주문 정보 입력 → 결제 의도 생성 (PENDING)
4단계: 고객이 PIN 입력 → 결제 승인 (APPROVED)
5단계: (에러 시) 백그라운드 복구 서비스가 자동 처리
```

**인프라 구성:**
- QR 서버: 자체 Redis + MySQL
- 모놀리스: 자체 Redis + MySQL
- 두 서버는 HTTP 통신으로 연결

---

### Q1-1. QR 토큰의 TTL이 10초인 이유는?

**답변:**

보안 때문입니다.

```
[QR 코드의 위험성]
- 화면에 노출되어 있음
- 다른 사람이 몰래 촬영 가능
- 캡처해서 나중에 사용 가능

[10초로 짧게 설정하면]
- 촬영해도 금방 만료됨
- 즉석에서 스캔해야만 유효함
- 토큰 탈취 공격 방지

[실제 시나리오]
정상: 고객 QR 띄움 → 점주 바로 스캔 (5초 이내) ✅
공격: 악의적 사용자가 QR 촬영 → 다른 매장 이동 → 스캔 시도 (10초 초과) ❌

만약 1분이면?
→ 촬영 후 다른 매장에서 결제 시도 가능
→ 고객 모르게 결제 피해 발생!
```

---

### Q1-2. QR 스캔 시 토큰을 즉시 삭제하는 이유는?

**답변:**

재사용 방지입니다. 하나의 QR은 단 한 번만 사용 가능해야 합니다.

```
[삭제 안 하면 발생하는 문제]
1. 점주 A가 고객 QR 스캔 → 세션 발급
2. 점주 B도 같은 QR 스캔 → 또 세션 발급!
3. 두 매장에서 동시에 결제 요청 가능
→ 고객 동의 없이 여러 결제 발생!

[삭제하면]
1. 점주 A가 고객 QR 스캔 → 세션 발급, QR 즉시 삭제
2. 점주 B가 같은 QR 스캔 → "토큰 없음" 에러
3. 하나의 QR = 하나의 결제만 가능 → 안전!

[코드]
// QrTokenService.java
public QrScanResponse scanAndConsumeQr(String tokenId, Long storeId) {
    QrToken token = getValidToken(tokenId);

    // 즉시 삭제 - 재사용 방지!
    qrTokenRepository.deleteById(tokenId);

    // 세션 토큰 발급
    QrScanSession session = createSession(token, storeId);
    return new QrScanResponse(session.getSessionToken());
}
```

---

### Q1-3. 세션 토큰(180초)과 QR 토큰(10초)을 분리한 이유는?

**답변:**

역할과 노출 위험도가 다르기 때문입니다.

```
[QR 토큰 - 10초]
역할: "나 여기 있어요" 알리기 (신원 확인)
위험도: 높음 (화면에 노출, 촬영 가능)
따라서: 최대한 짧게!

[세션 토큰 - 180초]
역할: 점주가 주문 입력하는 시간 확보
위험도: 낮음 (서버 간 통신에만 사용, 화면 노출 X)
따라서: 작업에 필요한 만큼 여유있게!

[실제 시나리오]
1. QR 스캔 (10초 내) ✓
2. 점주: "아메리카노 2잔 주문이요" - 메뉴 선택 (30초)
3. 점주: 수량 확인, 결제 요청 버튼 클릭 (10초)
4. 결제 의도 생성 (3분 내) ✓

총 소요: 약 40초 ~ 2분
→ 180초면 충분한 여유

만약 QR 토큰 하나로 처리하면?
→ 10초 안에 스캔 + 주문 입력 + 결제 요청 = 불가능!
```

---

### Q1-4. 고객이 아닌 점주가 먼저 결제를 시작하는 이유는?

**답변:**

오프라인 결제 특성 때문입니다.

```
[일반 온라인 결제]
고객이 주도:
1. 고객이 상품 선택
2. 고객이 결제 버튼 클릭
3. 결제 진행

[오프라인 QR 결제]
점주가 주도:
1. 고객이 구두로 주문 ("아메리카노 2잔이요")
2. 점주가 POS에 입력
3. 점주가 결제 요청
4. 고객이 승인

[이유]
- 고객은 주문 내용을 앱에 입력하지 않음
- 점주만 POS/앱에서 주문 내용 관리
- 점주가 주문 정보를 가지고 있으므로 점주가 시작

[흐름]
점주 앱 → QR 서버: "menuId:5 x 2개, menuId:8 x 1개 결제 요청"
QR 서버 → 고객 앱: "스타벅스에서 15,000원 결제 요청 도착" (알림)
고객 앱 → QR 서버: "승인합니다" (PIN 입력)
```

---

## Q2. 멱등성(Idempotency)을 어떻게 구현했나요?

### 답변:

멱등성은 "같은 요청을 여러 번 보내도 결과가 같다"는 것을 보장하는 개념입니다.

```
[왜 필요한가?]
네트워크는 불안정합니다:
- 요청 전송 중 타임아웃
- 응답 수신 중 연결 끊김
- 클라이언트가 결과를 모름 → 재시도

[재시도 시 문제]
결제 요청 → 타임아웃 → 재시도 → 또 결제?
→ 돈이 두 번 빠지면 안 됨!

[해결: 멱등성 키]
클라이언트가 고유한 키를 함께 전송:
POST /payments/approve
Header: Idempotency-Key: "abc-123"

서버 동작:
1. 첫 번째 요청: 처리 → 키와 결과 저장
2. 두 번째 요청: "이 키 이미 처리함" → 저장된 결과 반환

[코드]
// IdempotencyService.java
public IdemBegin beginOrLoad(UUID keyUuid, byte[] bodyHash) {
    Optional<IdempotencyKey> existing = repository.findById(keyUuid);

    if (existing.isPresent()) {
        // 이미 존재하는 키 → 기존 결과 사용
        return IdemBegin.ofExisting(existing.get());
    }

    // 새 키 → 생성하고 IN_PROGRESS로 마킹
    IdempotencyKey newKey = IdempotencyKey.builder()
        .keyUuid(keyUuid)
        .status(IdemStatus.IN_PROGRESS)
        .build();
    repository.save(newKey);
    return IdemBegin.ofCreated(newKey);
}
```

---

### Q2-1. 멱등성 키가 여러 개 사용되는데, 각각의 역할은?

**답변:**

총 3종류의 멱등성 키가 서로 다른 구간에서 중복을 방지합니다.

```
[1. 결제 의도 생성용]
구간: 점주 앱 → QR 서버
생성: 점주 앱이 UUID 생성
저장: QR MySQL (IdempotencyKey 테이블)
목적: 같은 주문으로 결제 의도 중복 생성 방지

시나리오:
점주가 "결제 요청" 버튼 연타
→ 같은 키로 여러 요청 전송
→ 서버: 첫 번째만 처리, 나머지는 기존 결과 반환


[2. 결제 승인용]
구간: 고객 앱 → QR 서버
생성: 고객 앱이 UUID 생성
저장: QR MySQL (IdempotencyKey 테이블)
목적: PIN 입력 후 승인 버튼 연타해도 한 번만 처리

시나리오:
고객이 "승인" 버튼 연타 (네트워크 느려서)
→ 같은 키로 여러 요청
→ 서버: 첫 번째만 결제 처리


[3. 자금 캡처용]
구간: QR 서버 → 모놀리스
생성: QR 서버가 PaymentIntent.publicId 기반으로 생성
저장: 모놀리스 MySQL (Transaction 테이블)
목적: 지갑에서 중복 차감 방지

시나리오:
QR 서버가 capture 요청 → 타임아웃 → 재시도
→ 같은 키로 요청
→ 모놀리스: "이미 처리함" → 기존 결과 반환 (중복 차감 X)
```

---

### Q2-2. 자금 캡처용 멱등성 키는 어디에 저장되나요?

**답변:**

QR 서버에는 저장하지 않습니다. PaymentIntent의 publicId로 언제든 다시 계산할 수 있기 때문입니다.

```
[결정적 함수 (Deterministic Function)]
같은 입력 → 항상 같은 출력

코드:
private String generateIdempotencyKey(PaymentIntent intent) {
    return UUID.nameUUIDFromBytes(
        ("capture:" + intent.getPublicId().toString()).getBytes()
    ).toString();
}

예시:
publicId = "abc-123"
→ SHA256("capture:abc-123")
→ 항상 "xxx-456"

언제 계산해도 같은 값!


[장점]
- 별도 컬럼 불필요 → 스키마 단순
- 저장 공간 절약
- 복구 시에도 같은 키 생성 가능 (publicId만 있으면 됨)


[모놀리스에서는?]
모놀리스는 이 키를 Transaction 테이블에 저장:

Transaction {
    transactionId: 98765,
    idempotencyKey: "xxx-456",  // 저장!
    amount: 15000,
    ...
}

→ "이 키로 거래했는지" 조회 가능
```

---

### Q2-3. 멱등성 키 상태가 IN_PROGRESS일 때 같은 요청이 오면?

**답변:**

HTTP 202 Accepted를 반환하고 "잠시 후 재시도"를 안내합니다.

```
[시나리오]
1. 요청 A 도착 → 키 상태: IN_PROGRESS 설정 → 처리 시작 (5초 걸림)
2. (2초 후) 요청 B 도착 → 같은 키
3. 키 상태 확인 → IN_PROGRESS (아직 처리 중)
4. 요청 B에게: "처리 중이야, 2초 후 다시 확인해"

[왜 202 Accepted?]
- 200 OK: 처리 완료 (아직 아님)
- 400/500: 에러 (에러 아님, 처리 중)
- 202 Accepted: "요청 접수됨, 나중에 결과 확인해"

[코드]
if (!begin.isCreated() && slot.getStatus() == IdemStatus.IN_PROGRESS) {
    return IdempotentResult.acceptedWithRetryAfterSeconds(2);
}

[응답]
HTTP/1.1 202 Accepted
Retry-After: 2

[클라이언트 동작]
1. 202 수신
2. 2초 대기
3. 같은 요청 재전송
4. 이번엔 DONE 상태 → 저장된 결과 반환 (200 OK)
```

---

### Q2-4. 멱등성 키의 bodyHash는 왜 필요한가요?

**답변:**

같은 키로 다른 내용의 요청을 보내는 것을 방지합니다.

```
[문제 시나리오]
요청 1: Idempotency-Key: "abc", Body: {amount: 10000}
요청 2: Idempotency-Key: "abc", Body: {amount: 50000}  // 같은 키, 다른 금액!

키만 확인하면?
→ "이미 처리함" → 10000원 결과 반환
→ 클라이언트는 50000원 결제한 줄 알고 있음
→ 불일치!

[해결: bodyHash]
요청 본문을 SHA-256 해시:
Hash({amount: 10000}) = "hash1"
Hash({amount: 50000}) = "hash2"

저장:
IdempotencyKey {
    keyUuid: "abc",
    bodyHash: "hash1",  // 원래 요청의 해시
    ...
}

검증:
if (stored.bodyHash != request.bodyHash) {
    throw IDEMPOTENCY_BODY_CONFLICT;  // 충돌!
}

[코드]
String canonicalBody = canonicalizeInitiateBody(req);
byte[] bodyHash = IdempotencyService.sha256(canonicalBody);

if (idempotencyService.isBodyConflict(slot, bodyHash)) {
    throw new CustomException(ErrorCode.IDEMPOTENCY_BODY_CONFLICT);
}
```

---

## Q3. 트랜잭션 경계를 어떻게 설계했나요?

### 답변:

외부 API 호출은 트랜잭션 밖에서, DB 작업만 짧은 트랜잭션으로 처리합니다.

```
[핵심 원칙]
트랜잭션 = DB 커넥션 점유
외부 API 호출 = 오래 걸림 (네트워크 대기)

트랜잭션 안에서 외부 API 호출
→ 오래 걸리는 동안 DB 커넥션 점유
→ 커넥션 고갈!

[수정 전 - 문제 있는 코드]
@Transactional  // 여기서 커넥션 획득
public void recover(PaymentIntent intent) {
    walletClient.checkPayment();   // 30초 대기
    walletClient.refund();         // 30초 대기
    repository.save(intent);       // 실제 DB 작업
}  // 여기서 커넥션 반환 (61초 후!)

[수정 후 - 트랜잭션 분리]
// @Transactional 없음!
public void recover(PaymentIntent intent) {
    // Phase 1: 외부 API (커넥션 사용 안 함)
    RecoveryResult result = performExternalRecovery(intent);

    // Phase 2: DB 저장 (짧은 트랜잭션)
    persistRecoveryResult(intentId, result);
}

private void persistRecoveryResult(Long intentId, RecoveryResult result) {
    transactionTemplate.executeWithoutResult(status -> {
        // 이 블록만 트랜잭션!
        PaymentIntent fresh = repository.findById(intentId);
        fresh.markRolledBack();
        repository.save(fresh);
    });  // 즉시 커넥션 반환
}
```

---

### Q3-1. @Transactional 안에서 외부 API를 호출하면 어떤 문제가 발생하나요?

**답변:**

DB 커넥션 풀이 고갈되어 전체 서비스가 마비됩니다.

```
[DB 커넥션 풀이란?]
- DB 연결 생성은 비용이 비쌈 (TCP 핸드셰이크, 인증 등)
- 미리 10~20개 만들어두고 재사용
- 요청 → 커넥션 빌림 → 작업 → 반환 → 다른 요청이 사용

[@Transactional의 동작]
메서드 시작: 커넥션 획득
메서드 종료: 커넥션 반환

[문제 시나리오 - 동시 복구 10건]
커넥션 풀: 10개

복구 1: 커넥션 획득 → 외부 API 30초 대기 중... (반환 안 함)
복구 2: 커넥션 획득 → 외부 API 30초 대기 중...
복구 3: 커넥션 획득 → 외부 API 30초 대기 중...
...
복구 10: 커넥션 획득 → 외부 API 30초 대기 중...

(11번째 요청)
일반 결제 요청: 커넥션 요청... 없음! 대기...
또 다른 요청: 커넥션 요청... 없음! 대기...

→ 30초 동안 모든 DB 작업 불가
→ 일반 결제도 안 됨
→ 전체 서비스 장애!

[해결 후]
외부 API 호출: 커넥션 사용 안 함
DB 저장: 1초만 커넥션 사용

→ 동시 복구 10건 + 일반 결제 100건도 정상 처리 가능!
```

---

### Q3-2. 트랜잭션 분리 후 원자성은 어떻게 보장하나요?

**답변:**

멱등성 키로 보장합니다. 서버가 중간에 죽어도 재시도 시 안전합니다.

```
[원자성(Atomicity)이란?]
"전부 성공 또는 전부 실패"
중간 상태가 없어야 함

[트랜잭션 분리 후 우려]
Phase 1: 모놀리스에 환불 요청 → 성공! (돈 돌려줌)
(여기서 서버 죽음) 💥
Phase 2: DB에 ROLLED_BACK 저장 → 실행 안 됨!

상태:
- 모놀리스: 환불됨 ✓
- QR DB: 아직 UNCERTAIN (환불 안 된 것처럼 보임)

다음 복구 시도:
- "아직 UNCERTAIN이네? 환불해야지"
- 또 환불 요청?!
→ 중복 환불 위험!

[멱등성 키로 해결]
1. 환불 요청: Idempotency-Key: "refund-xxx"
2. 모놀리스: 환불 처리 + 키 저장
3. 서버 죽음
4. 서버 재시작, 복구 서비스 실행
5. 환불 요청: Idempotency-Key: "refund-xxx" (같은 키!)
6. 모놀리스: "이 키 이미 처리함" → 기존 결과 반환 (중복 환불 X)
7. QR 서버: 결과 받음 → DB에 ROLLED_BACK 저장

→ 최종적으로 일관된 상태!
→ 원자성 없어도 멱등성으로 해결!
```

---

### Q3-3. TransactionTemplate을 사용한 이유는?

**답변:**

메서드 일부에만 트랜잭션을 적용하기 위해서입니다.

```
[@Transactional의 한계]
메서드 전체에 적용됨:

@Transactional
public void process() {
    step1();  // 트랜잭션 안
    step2();  // 트랜잭션 안
    step3();  // 트랜잭션 안
    // 메서드 끝날 때 커밋
}

일부만 트랜잭션 걸고 싶으면?
→ 메서드를 분리해야 함 (복잡)

[TransactionTemplate 장점]
코드 블록 단위로 적용:

public void process() {
    step1();  // 트랜잭션 밖

    transactionTemplate.executeWithoutResult(status -> {
        step2();  // 트랜잭션 안!
    });  // 여기서 커밋

    step3();  // 트랜잭션 밖
}

[실제 사용]
public void recoverSinglePayment(PaymentIntent intent) {
    // Phase 1: 외부 API - 트랜잭션 밖
    RecoveryResult result = performExternalRecovery(intent);

    // Phase 2: DB 저장 - 트랜잭션 안
    transactionTemplate.executeWithoutResult(status -> {
        PaymentIntent fresh = repository.findById(intentId).orElseThrow();
        fresh.markRolledBack(LocalDateTime.now(), result.getNote());
        repository.save(fresh);
    });
}
```

---

### Q3-4. 동시성 보호는 어떻게 하나요?

**답변:**

DB 조회 후 상태 검증, 낙관적 락(@Version)을 사용합니다.

```
[문제 시나리오]
복구 서비스 A: Intent 조회 (UNCERTAIN)
복구 서비스 B: Intent 조회 (UNCERTAIN)
복구 서비스 A: 환불 요청 → 성공 → ROLLED_BACK 저장
복구 서비스 B: 환불 요청 → 성공 (멱등성으로 OK) → ROLLED_BACK 저장

→ 두 번 저장 시도 (비효율, 잠재적 충돌)

[해결 1: 상태 재검증]
private void persistRecoveryResult(Long intentId, RecoveryResult result) {
    transactionTemplate.executeWithoutResult(status -> {
        PaymentIntent fresh = repository.findById(intentId).orElseThrow();

        // 동시성 보호: 이미 처리된 경우 스킵
        if (fresh.getStatus() != PaymentStatus.UNCERTAIN) {
            log.info("이미 처리됨 - 스킵");
            return;  // 아무것도 안 함
        }

        fresh.markRolledBack(...);
        repository.save(fresh);
    });
}

[해결 2: 낙관적 락 (@Version)]
@Entity
public class PaymentIntent {
    @Version
    private Long version;  // 자동 증가
}

동작:
1. 조회 시 version 포함: {id: 123, status: UNCERTAIN, version: 1}
2. 저장 시: UPDATE ... WHERE id = 123 AND version = 1
3. 성공하면 version = 2로 증가
4. 다른 트랜잭션이 먼저 수정했으면? version 불일치 → 예외 발생
```

---

## Q4. 타임아웃 전략을 설명해주세요.

### 답변:

용도별로 다른 타임아웃을 적용하여 성능과 안정성을 최적화했습니다.

```
[RestTemplate 3종류]

1. restTemplate (기본, 읽기용)
   - Connect Timeout: 3초
   - Read Timeout: 5초
   - 재시도: 있음
   - 용도: 잔액 조회, 메뉴 조회, 가게 정보 조회

2. writeRestTemplate (쓰기용, Fail-Fast)
   - Connect Timeout: 2초
   - Read Timeout: 3초
   - 재시도: 없음 (maxAttempts: 1)
   - 용도: 결제 캡처, 환불

3. recoveryRestTemplate (복구용)
   - Connect Timeout: 5초
   - Read Timeout: 10초
   - 재시도: 3회
   - 용도: 백그라운드 복구 작업

[설정 파일 - application.yml]
rest-template:
  connect-timeout: 3000
  read-timeout: 5000

rest-template-write:
  connect-timeout: 2000
  read-timeout: 3000

rest-template-recovery:
  connect-timeout: 5000
  read-timeout: 10000
```

---

### Q4-1. 결제 캡처에 재시도를 하지 않는 이유는?

**답변:**

사용자 경험(UX)을 위해서입니다. 빠른 실패가 오래 기다리는 것보다 낫습니다.

```
[재시도 있을 때 - 최악의 경우]
설정:
- 타임아웃: 30초
- 재시도: 2회
- 대기: 1초

계산:
1차 시도: 30초 대기 → 타임아웃
대기: 1초
2차 시도: 30초 대기 → 타임아웃
총: 61초!

고객 경험:
"결제 버튼 눌렀는데 1분 동안 로딩만 돌아요..."
"앱이 죽은 건가? 강제 종료해야 하나?"
"결제된 건지 안 된 건지 모르겠어요"
→ 최악의 경험! 😡

[Fail-Fast - 빠른 실패]
설정:
- 타임아웃: 3초
- 재시도: 없음

계산:
1차 시도: 3초 대기 → 타임아웃
총: 3초!

고객 경험:
"결제 처리 중 문제가 발생했습니다. 다시 시도해주세요"
→ 3초 만에 명확한 피드백
→ 다시 시도 가능
→ 훨씬 나은 경험! 😊

[실제 결제가 됐을 수도 있는데?]
→ UNCERTAIN 상태로 마킹
→ 복구 서비스가 10초 후 자동 확인
→ 결제됐으면 환불, 안 됐으면 그냥 종료
→ 데이터 정합성 보장!
```

---

### Q4-2. 복구용 RestTemplate은 왜 타임아웃이 더 긴가요?

**답변:**

사용자가 기다리지 않는 백그라운드 작업이기 때문입니다.

```
[결제 캡처 - 3초]
상황: 고객이 화면 보면서 대기 중
심리: "빨리 결과 알려줘!"
요구: 빠른 응답!
실패 시: 즉시 안내 → 재시도 유도

[복구 작업 - 10초]
상황: 서버 백그라운드에서 10초마다 자동 실행
심리: (사용자 없음)
요구: 성공률이 더 중요
실패 시: 10초 후 다시 시도

[왜 10초 + 재시도 3회?]
- 모놀리스가 잠깐 느려질 수 있음
- 네트워크 일시적 불안정 가능
- 여유있게 기다리면 성공 확률 높아짐
- 어차피 사용자가 안 기다림 → 천천히 해도 됨

[코드]
@Bean("writeRestTemplate")
public RestTemplate writeRestTemplate() {
    return builder
        .setReadTimeout(Duration.ofMillis(3000))  // 3초
        .build();
}

@Bean("recoveryRestTemplate")
public RestTemplate recoveryRestTemplate() {
    return builder
        .setReadTimeout(Duration.ofMillis(10000))  // 10초
        .build();
}
```

---

### Q4-3. 모든 API에 Fail-Fast를 적용하면 안 되나요?

**답변:**

읽기 작업에는 재시도가 유리합니다.

```
[읽기 vs 쓰기 특성]

읽기 (잔액 조회, 메뉴 조회):
- 부작용 없음 (Side Effect Free)
- 10번 조회해도 데이터 변하지 않음
- 일시적 실패 → 재시도로 해결 가능
- 예: "잔액 조회 실패" → 1초 후 재시도 → 성공!

쓰기 (결제 캡처):
- 부작용 있음 (돈이 빠짐)
- 결과 불확실 시 위험
- 재시도하면 중복 처리 가능성
- 멱등성 키로 방지하지만, 대기 시간 증가

[적용 전략]
읽기: 재시도 O
- 부작용 없음
- 성공률 높이는 게 유리
- 잠깐 기다려도 괜찮음 (사용자 기다리는 중 아님)

쓰기: 재시도 X (Fail-Fast)
- 빠른 실패 → 명확한 피드백
- 복구 서비스에 위임
- UX 우선

복구: 재시도 O
- 백그라운드 작업
- 성공률이 중요
- 시간 제약 없음
```

---

### Q4-4. Circuit Breaker는 어떻게 설정되어 있나요?

**답변:**

서비스별로 다른 임계값을 적용합니다.

```
[Circuit Breaker란?]
연속 실패 시 더 이상 요청하지 않고 바로 실패 처리
→ 장애 서비스에 부하 주지 않음
→ 빠른 실패로 리소스 보호

[상태]
CLOSED: 정상 동작, 요청 통과
OPEN: 차단, 즉시 실패 반환
HALF_OPEN: 일부 요청만 테스트

[설정 - application.yml]
resilience4j:
  circuitbreaker:
    configs:
      strict:  # WalletClient용 (엄격)
        slidingWindowSize: 5
        failureRateThreshold: 40  # 40% 실패 시 OPEN
        waitDurationInOpenState: 30s

      lenient:  # NotificationClient용 (관대)
        slidingWindowSize: 20
        failureRateThreshold: 70  # 70% 실패해야 OPEN
        waitDurationInOpenState: 15s

      recovery:  # 복구용
        slidingWindowSize: 10
        failureRateThreshold: 60
        waitDurationInOpenState: 15s

[왜 다르게?]
- 결제(strict): 실패에 민감, 빠르게 차단
- 알림(lenient): 실패해도 결제에 영향 없음, 관대하게
- 복구(recovery): 백그라운드, 중간 수준
```

---

## Q5. UNCERTAIN 상태와 복구 메커니즘을 설명해주세요.

### 답변:

UNCERTAIN은 "결과를 알 수 없는" 상태입니다. 타임아웃 등으로 결제 성공/실패를 확인할 수 없을 때 사용합니다.

```
[UNCERTAIN이 필요한 이유]
자금 캡처 요청 후 타임아웃:
- 모놀리스가 처리했는지 안 했는지 모름
- 돈이 빠졌는지 안 빠졌는지 모름

섣불리 판단하면 안 됨:
- "실패"로 처리 → 실제로 돈 빠졌으면? 고객 손해 (이중 결제 위험)
- "성공"으로 처리 → 실제로 안 빠졌으면? 매장 손해 (무료 제공)

→ 일단 UNCERTAIN으로 두고, 나중에 정확히 확인!

[복구 메커니즘]
@Scheduled(fixedRate = 10000)  // 10초마다 실행
public void recoverPeriodically() {
    // 1. UNCERTAIN 상태 Intent 조회
    List<PaymentIntent> targets = repository.findByStatus(UNCERTAIN);

    for (PaymentIntent intent : targets) {
        // 2. 모놀리스에 실제 결제 여부 확인
        boolean exists = walletClient.checkPayment(idempotencyKey);

        if (exists) {
            // 3a. 결제됐으면 → 환불
            walletClient.refund(...);
        }
        // 3b. 결제 안 됐으면 → 아무것도 안 함

        // 4. ROLLED_BACK으로 상태 변경
        intent.setStatus(ROLLED_BACK);
    }
}
```

---

### Q5-1. 타임아웃 발생 시 실제로 결제가 됐는지 어떻게 아나요?

**답변:**

멱등성 키로 모놀리스에 직접 조회합니다.

```
[흐름]
1. 자금 캡처 시 멱등성 키 생성
   publicId = "abc-123"
   idempotencyKey = SHA256("capture:abc-123") = "xxx-456"

2. 요청: POST /capture (Idempotency-Key: "xxx-456")

3. 타임아웃 발생 → UNCERTAIN 상태로 마킹

4. 복구 서비스 실행 (10초 후)

5. 같은 멱등성 키 재생성
   publicId = "abc-123" (DB에 저장되어 있음)
   idempotencyKey = SHA256("capture:abc-123") = "xxx-456" (같은 값!)

6. 모놀리스에 조회
   GET /internal/payments/check?idempotencyKey=xxx-456

7. 모놀리스 응답
   {"exists": true, "transactionId": 98765}  // 결제 있음
   또는
   {"exists": false}  // 결제 없음

[코드]
PaymentCheckResponse checkResult =
    walletClient.checkPaymentForRecovery(idempotencyKey);

if (checkResult.isExists()) {
    // 결제됨 → 환불 필요
} else {
    // 결제 안 됨 → 환불 불필요
}
```

---

### Q5-2. 결제가 됐으면? 안 됐으면?

**답변:**

```
[케이스 1: 결제가 됐을 때 - exists: true]

상황:
- 모놀리스에서 돈은 빠짐
- 응답만 못 받음

처리:
- 환불 요청 (refundForRecovery)
- 고객 지갑에 돈 돌려줌
- Intent 상태: ROLLED_BACK

코드:
if (checkResult.isExists()) {
    RefundRequest request = RefundRequest.builder()
        .walletId(intent.getWalletId())
        .amount(intent.getAmount())
        .originalTransactionId(checkResult.getTransactionId())
        .reason("UNCERTAIN 상태 자동 복구")
        .build();

    walletClient.refundForRecovery(request, refundIdempotencyKey);
    return RecoveryResult.refundSuccess("환불 완료");
}


[케이스 2: 결제가 안 됐을 때 - exists: false]

상황:
- 요청이 모놀리스에 도달하기 전 끊김
- 또는 모놀리스가 처리하기 전 타임아웃
- 돈 빠진 적 없음

처리:
- 환불 필요 없음!
- 그냥 Intent 상태만 ROLLED_BACK으로 변경

코드:
if (!checkResult.isExists()) {
    log.info("결제 미발생 확인");
    return RecoveryResult.noPaymentFound("결제 미발생 - 복구 완료");
}


[결과]
두 경우 모두 최종 상태: ROLLED_BACK
하지만 실제 처리는 다름:
- 케이스 1: 환불 수행
- 케이스 2: 아무것도 안 함

→ 데이터 정합성 보장!
```

---

### Q5-3. 복구 중 서버가 또 죽으면?

**답변:**

환불도 멱등성 키가 있어서 안전합니다.

```
[시나리오]
1. 복구 서비스: 환불 요청 (Idempotency-Key: "refund-xxx")
2. 모놀리스: 환불 처리 완료 (돈 돌려줌)
3. 응답 반환 중... 서버 죽음 💥
4. (QR 서버: DB 저장 못 함, 아직 UNCERTAIN)

5. 서버 재시작
6. 복구 서비스 다시 실행
7. "아직 UNCERTAIN이네? 처리하자"
8. 모놀리스에 조회: "결제 있었어?" → "있었어"
9. 환불 요청 (Idempotency-Key: "refund-xxx") ← 같은 키!
10. 모놀리스: "이 키로 이미 환불했어" → 기존 결과 반환
11. QR 서버: 결과 받음 → ROLLED_BACK 저장

→ 중복 환불 없음! ✅

[왜 가능?]
환불 멱등성 키도 publicId 기반:

String refundIdempotencyKey = UUID.nameUUIDFromBytes(
    ("refund:" + intent.getPublicId().toString()).getBytes()
).toString();

→ 서버가 몇 번 죽어도 같은 키 생성
→ 모놀리스에서 중복 처리 방지
```

---

### Q5-4. 복구 작업이 중복 실행되면 어떻게 되나요?

**답변:**

AtomicBoolean.compareAndSet()으로 락을 걸어 방지합니다.

```
[문제 상황]
@Scheduled(10초 간격)으로 실행되는데,
복구 작업이 10초 이상 걸리면?

시간: 0초   10초   20초   30초
       │      │      │      │
       ▼      ▼      ▼      ▼
     복구1  복구2  복구3  복구4
     시작   시작?  시작?  시작?
     (30초
      걸림)

복구1이 끝나기 전에 복구2, 3, 4가 시작되면?
→ 같은 Intent를 여러 번 처리 시도
→ 비효율 + 잠재적 문제

[해결: compareAndSet]
private final AtomicBoolean isRecovering = new AtomicBoolean(false);

public void recoverPeriodically() {
    // 락 획득 시도 (원자적 연산)
    if (!isRecovering.compareAndSet(false, true)) {
        log.debug("이미 복구 작업 진행 중 - 스킵");
        return;
    }

    try {
        doRecover();
    } finally {
        isRecovering.set(false);  // 락 해제
    }
}

[compareAndSet 동작]
"현재 값이 false면 true로 바꾸고 true 반환"
"현재 값이 true면 아무것도 안 하고 false 반환"
이 과정이 원자적(atomic)으로 실행!

결과:
복구1: compareAndSet(false, true) → true → 진행
복구2: compareAndSet(false, true) → false (이미 true) → 스킵
복구3: compareAndSet(false, true) → false → 스킵
복구1 종료: set(false)
복구4: compareAndSet(false, true) → true → 진행
```

---

## Q6. QR 서버와 모놀리스의 데이터 동기화는?

### 답변:

Cache-Aside 패턴과 Webhook Push를 병행합니다.

```
[데이터 분리 원칙]
각 서비스가 자신의 데이터를 관리:

QR MySQL:
- PaymentIntent (결제 의도)
- PaymentIntentItem (주문 항목)
- IdempotencyKey (멱등성)

QR Redis:
- QrToken (QR 토큰, TTL 10초)
- QrScanSession (세션, TTL 180초)
- Menu Cache (메뉴 캐시)
- Store Cache (매장 캐시)

모놀리스 MySQL:
- Menu (메뉴 원본)
- Store (매장 원본)
- Customer (고객)
- Wallet (지갑)
- Transaction (거래)

[캐시 전략: Cache-Aside]
1. QR 서버가 메뉴 정보 필요
2. QR Redis에서 먼저 조회
3. 있으면 → 바로 사용 (Cache Hit)
4. 없으면 → 모놀리스 조회 → Redis에 저장 (Cache Miss)

[캐시 갱신: Webhook Push]
1. 점주가 모놀리스에서 메뉴 가격 변경
2. 모놀리스 → QR 서버: "메뉴 123 변경됨" (Webhook)
3. QR 서버: 캐시에서 메뉴 123 삭제
4. 다음 조회 시 새 값 가져옴
```

---

### Q6-1. 메뉴 정보를 QR 서버 Redis에 캐싱하는 이유는?

**답변:**

성능 향상과 모놀리스 부하 감소를 위해서입니다.

```
[캐싱 안 하면]
결제 요청마다:
QR 서버 → HTTP → 모놀리스 → DB 조회 → 응답

문제:
- 네트워크 왕복 지연: 10~50ms
- 모놀리스 부하 증가
- 모놀리스 장애 시 메뉴 조회도 불가
- 트래픽 증가 시 병목

[캐싱하면]
QR 서버 → 로컬 Redis → 즉시 응답

장점:
- 응답 속도: 50ms → 1ms
- 모놀리스 부하 감소 (대부분 캐시 히트)
- 모놀리스 잠깐 죽어도 캐시로 서비스 가능

[코드 - MenuClient.java]
public List<MenuResponse> getMenus(List<Long> menuIds) {
    List<MenuResponse> cachedMenus = new ArrayList<>();
    List<Long> missingIds = new ArrayList<>();

    // 1. 캐시에서 먼저 조회
    for (Long menuId : menuIds) {
        Optional<MenuResponse> cached = cacheRepository.findById(menuId);
        if (cached.isPresent()) {
            cachedMenus.add(cached.get());  // Cache Hit!
        } else {
            missingIds.add(menuId);  // Cache Miss
        }
    }

    // 2. 캐시 미스만 모놀리스에서 조회
    if (!missingIds.isEmpty()) {
        List<MenuResponse> fetched = fetchFromMonolith(missingIds);
        // 3. 캐시에 저장
        fetched.forEach(menu -> cacheRepository.save(menu.getMenuId(), menu));
        cachedMenus.addAll(fetched);
    }

    return cachedMenus;
}
```

---

### Q6-2. 캐시 불일치 문제는 어떻게 해결하나요?

**답변:**

Webhook Push + TTL + 서버 사이드 가격 계산으로 해결합니다.

```
[문제]
점주가 메뉴 가격 변경: 5000원 → 6000원
모놀리스 DB: 6000원 ✓
QR Redis 캐시: 5000원 ✗ (아직 옛날 값)
→ 잘못된 가격으로 결제!

[해결 1: Webhook Push - 즉시 갱신]
모놀리스:
@Transactional
public void updateMenu(Menu menu) {
    menuRepository.save(menu);
    webhookClient.notify("MENU_UPDATED", menu.getId());
}

QR 서버:
@PostMapping("/webhook/menu-updated")
public void onMenuUpdated(@RequestBody WebhookPayload payload) {
    cacheRepository.delete(payload.getMenuId());
    log.info("메뉴 캐시 삭제: {}", payload.getMenuId());
}

→ 메뉴 변경 즉시 캐시 무효화
→ 다음 조회 시 새 값 가져옴

[해결 2: TTL - 최종 일관성]
캐시에 TTL 설정 (예: 1시간)
Webhook 실패해도 1시간 후에는 자동 갱신

[해결 3: 서버 사이드 가격 계산 - 안전장치]
클라이언트가 보낸 가격 무시, 서버에서 직접 계산:

long total = 0L;
for (PaymentInitiateItemDto item : req.getOrderItems()) {
    MenuResponse m = menuById.get(item.getMenuId());
    total += (long) m.getPrice() * item.getQuantity();
    //          ↑ 서버에서 조회한 가격 사용!
}

→ 캐시가 잠깐 틀려도 최신 조회 가격으로 결제
```

---

### Q6-3. intentId를 모놀리스에 전달하지 않는 이유는?

**답변:**

MSA(마이크로서비스) 원칙: 각 서비스가 자체 데이터를 독립적으로 관리합니다.

```
[현재 설계]
QR 서버: PaymentIntent (intentId) - 결제 의도 관리
모놀리스: Transaction (transactionId) - 실제 거래 관리

연결고리: 멱등성 키만!

[intentId 공유하면 발생하는 문제]

1. 서비스 간 결합도 증가
   - QR 서버의 intentId가 모놀리스 스키마에 포함
   - QR 서버 스키마 변경 시 모놀리스도 수정 필요
   - 독립 배포 어려움

2. 도메인 침범
   - "결제 의도"는 QR 서버의 개념
   - 모놀리스는 "거래"만 알면 됨
   - 각자의 도메인 용어 사용

3. 확장성 제한
   - 나중에 다른 결제 서비스 추가 시
   - 모놀리스가 모든 서비스의 ID 알아야 함
   - 복잡도 급증

[올바른 설계]
QR 서버 → 모놀리스: "이 지갑에서 이 금액 차감해줘" + 멱등성 키
모놀리스: 자체 transactionId 생성, 멱등성 키 저장
나중에 조회: 멱등성 키로 연결

→ 각 서비스 독립적
→ 멱등성 키가 유일한 연결고리
```

---

## Q7. 알림을 모놀리스에 위임하는 이유는?

### 답변:

알림 인프라(SSE 연결, FCM 토큰)가 모놀리스에 있기 때문입니다.

```
[알림 전송에 필요한 것들]
1. 고객의 디바이스 토큰 (FCM Token)
   - 위치: 모놀리스 DB
   - 고객이 앱 설치 시 등록

2. SSE 연결
   - 고객 앱 ↔ 서버 실시간 연결
   - 현재: 모놀리스에 연결됨

3. 알림 서비스 (Firebase SDK 등)
   - 현재: 모놀리스에 설정됨

[QR 서버에서 직접 보내려면?]
방법 1: 고객 앱이 QR 서버에도 SSE 연결
→ 두 서버에 동시 연결? 비효율, 복잡

방법 2: FCM 토큰을 QR 서버로 복제
→ 토큰 갱신 시 동기화 문제
→ 데이터 중복

방법 3: Firebase SDK를 QR 서버에도 설정
→ 설정 중복
→ 관리 포인트 증가

[현재 설계 - 위임]
QR 서버:
notificationClient.sendToCustomer(
    customerId,
    "PAYMENT_REQUEST",
    "스타벅스에서 15,000원 결제 요청"
);

→ 모놀리스: "customerId=123에게 알림 보내줘"
→ 모놀리스가 FCM 토큰 조회 → Firebase 전송

간단하고 효율적!
```

---

### Q7-1. 알림이 동기로 처리되는 이유는?

**답변:**

결제 요청 알림은 즉시 전달되어야 고객이 승인할 수 있기 때문입니다.

```
[오프라인 결제 시나리오]
1. 점주: 주문 입력 완료, 결제 요청
2. 고객: 알림 받고 PIN 입력
3. 결제 완료

[비동기라면?]
1. 점주: 결제 요청
2. QR 서버: "알림은 큐에 넣고 나중에..."
3. 점주 앱: "결제 요청 완료" (고객은 아직 모름)
4. (30초 ~ 1분 후) 고객: "어? 알림 왔네"
5. 점주 & 고객: 어색한 침묵...

→ 오프라인에서 서로 기다리는 상황
→ UX 최악!

[동기라면]
1. 점주: 결제 요청
2. QR 서버: 모놀리스에 알림 요청 (동기, 기다림)
3. 모놀리스: 고객에게 즉시 전송
4. 고객: 바로 알림 받음 (1~2초)
5. QR 서버: 점주 앱에 응답
6. 점주: "결제 요청 완료" → 고객도 이미 알림 받음

→ 자연스러운 흐름!

[코드 주석]
// 결제 요청 알림 - 동기 전송 (고객이 즉시 알림을 받아야 승인 가능)
try {
    notificationClient.sendToCustomer(
        session.getCustomerId(),
        "PAYMENT_REQUEST",
        notificationContent
    );
} catch (Exception e) {
    // 실패해도 결제 진행 (아래 설명)
}
```

---

### Q7-2. 알림 실패 시 결제는 어떻게 되나요?

**답변:**

결제는 정상 진행됩니다. 알림은 "있으면 좋은 것"이지 필수가 아닙니다.

```
[코드]
try {
    notificationClient.sendToCustomer(...);
} catch (Exception e) {
    log.warn("알림 전송 실패: {}", e.getMessage());
    // 예외를 다시 던지지 않음!
}

// 알림 성공/실패와 관계없이 여기까지 옴
idempotencyService.complete(...);
return IdempotentResult.created(res);

[이유]
알림 실패해도 결제는 가능:
- 고객이 앱 열면 결제 요청 목록에 표시됨
- 점주가 구두로 알려줄 수 있음 ("결제 확인해주세요")
- 알림은 편의 기능

알림 때문에 결제 전체가 실패하면?
- 알림 서버 장애 → 결제 불가
- 불필요한 서비스 간 장애 전파

[Resilience4j Fallback]
@CircuitBreaker(name = "notificationClient", fallbackMethod = "sendToCustomerFallback")
public void sendToCustomer(Long customerId, String type, String content) {
    // 알림 전송
}

private void sendToCustomerFallback(Long customerId, String type, String content, Throwable t) {
    log.warn("Notification 전송 Fallback: {}", t.getMessage());
    // 아무것도 안 함 = 조용히 실패
}

→ 알림 장애가 결제 장애로 이어지지 않음!
```

---

## Q8. 보안 관련 질문

### Q8-1. publicId와 intentId를 분리한 이유는?

**답변:**

보안을 위해서입니다. 내부 ID를 외부에 노출하면 위험합니다.

```
[intentId - 내부용]
타입: Long (auto-increment)
예시: 1, 2, 3, 4, 5, ..., 12345

문제점:
1. 예측 가능
   "현재 ID가 12345면, 12344, 12346도 있겠네?"

2. 전체 규모 노출
   "ID가 12345면 결제가 만 건 이상?"
   → 비즈니스 정보 유출

3. 무작위 대입 공격
   URL: /payments/12345/approve
   공격자: /payments/12344/approve, /payments/12346/approve, ...
   → 다른 사람 결제 정보 접근 시도

[publicId - 외부용]
타입: UUID
예시: "550e8400-e29b-41d4-a716-446655440000"

장점:
1. 예측 불가능 (2^128 가지)
2. 전체 규모 알 수 없음
3. 무작위 대입 불가능

[사용 구분]
내부 (DB 조회): intentId
- 인덱스 효율적 (Long)
- 조인, 정렬 빠름

외부 (API): publicId
- URL: /payments/{publicId}/approve
- 응답: {"intentPublicId": "550e8400-..."}
- 안전하게 노출 가능

[코드]
@Entity
public class PaymentIntent {
    @Id @GeneratedValue
    private Long intentId;  // 내부용 PK

    @Column(unique = true)
    private UUID publicId;  // 외부 노출용
}
```

---

### Q8-2. 점주가 보낸 금액을 그대로 사용하지 않는 이유는?

**답변:**

가격 위변조 방지를 위해 서버에서 직접 계산합니다.

```
[클라이언트를 믿으면 발생하는 문제]

악의적인 점주 앱 (해킹/변조):
POST /initiate
{
    "storeId": 100,
    "items": [
        {"menuId": 5, "price": 100, "quantity": 2}
        //              ↑ 원래 4500원인데 100원으로 조작!
    ]
}

서버가 그대로 믿으면:
총액 = 100 × 2 = 200원
→ 4500원짜리 아메리카노를 200원에 결제!

[현재 설계 - 서버 사이드 계산]

점주 앱 요청:
{
    "storeId": 100,
    "items": [
        {"menuId": 5, "quantity": 2}
        // price 필드 없음!
    ]
}

서버 처리:
// 1. menuId로 실제 가격 조회
MenuResponse menu = menuClient.getMenu(5);
// menu.getPrice() = 4500 (서버에서 조회한 실제 가격)

// 2. 서버에서 계산
long total = 0L;
for (PaymentInitiateItemDto item : req.getOrderItems()) {
    MenuResponse m = menuById.get(item.getMenuId());
    total += (long) m.getPrice() * item.getQuantity();
    //              ↑ 서버 가격 사용!
}
// total = 4500 × 2 = 9000원

→ 클라이언트가 가격을 조작해도 무시됨!
→ 항상 정확한 가격으로 결제
```

---

### Q8-3. 메뉴가 다른 매장 것인지 어떻게 검증하나요?

**답변:**

메뉴의 storeId와 요청의 storeId를 비교합니다.

```
[공격 시나리오]
악의적인 점주 A:
- A 매장 점주
- B 매장에 1000원짜리 메뉴 있음 (menuId: 999)
- A 매장에서 B 매장 메뉴로 결제 시도

요청:
{
    "storeId": 100,  // A 매장
    "items": [
        {"menuId": 999, "quantity": 1}  // B 매장의 저렴한 메뉴!
    ]
}

[검증 코드]
List<MenuResponse> menus = menuClient.getMenus(menuIds);

for (MenuResponse m : menus) {
    // 교차 매장 검증
    if (!Objects.equals(m.getStoreId(), req.getStoreId())) {
        throw new CustomException(ErrorCode.MENU_CROSS_STORE_CONFLICT);
    }

    // 메뉴 활성화 검증
    if (!m.isActive()) {
        throw new CustomException(ErrorCode.MENU_UNAVAILABLE);
    }

    // 품절 검증
    if (m.isSoldOut()) {
        throw new CustomException(ErrorCode.MENU_UNAVAILABLE);
    }
}

[결과]
menu.getStoreId() = 200 (B 매장)
req.getStoreId() = 100 (A 매장)
200 ≠ 100 → MENU_CROSS_STORE_CONFLICT 예외!

→ 다른 매장 메뉴로 결제 불가
→ 비활성 메뉴로 결제 불가
→ 품절 메뉴로 결제 불가
```

---

### Q8-4. PIN 검증은 어디서 하나요?

**답변:**

모놀리스에서 검증합니다. 고객 정보가 모놀리스에 있기 때문입니다.

```
[PIN 저장 위치]
모놀리스 MySQL:
Customer {
    customerId: 123,
    pinHash: "hashed_pin",  // 해시된 PIN
    ...
}

[검증 흐름]
1. 고객 앱: POST /payments/{id}/approve (PIN: "1234")
2. QR 서버: 모놀리스에 PIN 검증 요청
   POST /internal/customers/{id}/pin-verify
   Body: {"pin": "1234"}
3. 모놀리스:
   - DB에서 고객 조회
   - 저장된 pinHash와 비교
   - 결과 반환: {"verified": true/false}
4. QR 서버:
   - verified = true → 결제 진행
   - verified = false → 에러 반환

[코드 - CustomerClient.java]
@CircuitBreaker(name = "customerClient")
public boolean verifyPin(Long customerId, String pin) {
    String url = monolithUrl + "/internal/customers/" + customerId + "/pin-verify";

    PinVerifyRequest body = new PinVerifyRequest(pin);

    ResponseEntity<PinVerifyResponse> response = restTemplate.exchange(
        url, HttpMethod.POST,
        new HttpEntity<>(body, headers),
        PinVerifyResponse.class
    );

    return response.getBody().isVerified();
}

[왜 QR 서버에서 직접 안 하나?]
- 고객 정보는 모놀리스의 도메인
- PIN 해시도 모놀리스 DB에 저장
- QR 서버로 복제하면 보안 위험 증가
- 각 서비스가 자신의 도메인만 관리 (MSA 원칙)
```

---

## Q9. 이 시스템의 단일 장애점(SPOF)은?

### 답변:

모놀리스입니다. 모놀리스가 죽으면 QR 서버가 살아있어도 결제가 불가능합니다.

```
[모놀리스 의존 기능]
1. PIN 검증 → CustomerClient → 모놀리스
2. 자금 캡처 → WalletClient → 모놀리스
3. 알림 전송 → NotificationClient → 모놀리스
4. 메뉴 조회 (캐시 미스 시) → MenuClient → 모놀리스

[모놀리스 죽으면?]
- PIN 검증 불가 → 결제 승인 불가
- 자금 캡처 불가 → 돈 차감 불가
- 알림 불가 → 고객이 결제 요청 모름

→ QR 서버가 정상이어도 결제 불가능!

[현재 완화 방법]
1. Circuit Breaker
   - 모놀리스 장애 시 빠른 실패
   - 무한 대기 방지

2. 캐시
   - 메뉴/매장 정보는 캐시로 조회
   - 모놀리스 부하 감소

3. UNCERTAIN 상태
   - 타임아웃 시 안전하게 처리
   - 나중에 복구

[근본적 해결]
모놀리스 분리 (아래 Q10 참고)
```

---

## Q10. 모놀리스를 분리한다면 어떤 순서로?

### 답변:

비즈니스 중요도와 분리 용이성을 고려하여 단계적으로 분리합니다.

```
[1단계: 알림 서비스 분리]

이유:
- 다른 서비스에 영향 적음 (실패해도 결제 됨)
- 메시지 큐 도입하기 좋은 시작점
- 분리 난이도 낮음

변경 전: QR 서버 → HTTP → 모놀리스 알림
변경 후: QR 서버 → 메시지 큐 → 알림 서비스

장점:
- 비동기 처리 가능
- 알림 서비스 장애가 결제에 영향 없음
- 알림 재시도 용이


[2단계: 지갑 서비스 분리]

이유:
- 가장 중요한 도메인 (돈!)
- 트래픽 집중 (모든 결제가 사용)
- 독립적 스케일링 필요

변경 후:
- Wallet Service (별도 서비스)
- 자체 DB
- QR 서버와 HTTP 또는 gRPC 통신

주의:
- 분산 트랜잭션 고려
- 멱등성 더욱 중요


[3단계: 고객/매장 서비스 분리]

이유:
- 조회 위주 (캐싱으로 부하 감소 가능)
- 상대적으로 변경 적음

변경 후:
- Customer Service
- Store Service
- Menu Service


[주의사항]
한 번에 다 분리하지 않기!
- 운영 복잡도 급증
- 네트워크 장애점 증가
- 디버깅 어려움
- 팀 역량 고려

점진적 분리:
모놀리스 → 모놀리스 + 알림 → 모놀리스 + 알림 + 지갑 → ...
```

---

## Q11. 현재 아키텍처의 한계점은?

### 답변:

```
[1. 동기 통신 의존]

문제:
- 모놀리스 느려지면 QR 서버도 느려짐
- 장애 전파

예시:
모놀리스 응답 5초 → QR 서버 응답 5초 → 고객 5초 대기

해결:
- 메시지 큐 도입 (Kafka, RabbitMQ)
- 이벤트 기반 아키텍처
- 비동기 처리


[2. 복구 서비스 단일 인스턴스 문제]

문제:
- QR 서버 스케일 아웃 시 복구 서비스도 여러 개
- AtomicBoolean은 단일 JVM 내에서만 동작
- 여러 인스턴스가 동시에 복구 시도 가능

현재:
서버 1개: AtomicBoolean으로 중복 방지 ✓
서버 3개: 각각의 AtomicBoolean... 서로 모름! ✗

해결:
- 분산 락 (Redis Lock, DB Lock)
- 리더 선출 (하나의 인스턴스만 복구 담당)
- 메시지 큐 기반 복구 (Consumer 하나만 처리)


[3. 캐시 일관성]

문제:
- Webhook 실패 시 캐시 불일치
- TTL까지 옛날 데이터 사용

예시:
메뉴 가격 5000 → 6000
Webhook 실패
캐시: 5000 (틀림)
→ 잘못된 가격 표시 (결제는 서버 계산으로 정확)

해결:
- TTL 짧게 설정
- 결제 시 항상 최신 조회
- 이벤트 기반 캐시 갱신


[4. 모니터링 부재]

문제:
- UNCERTAIN 상태 증가 감지 어려움
- 복구 실패 추적 어려움

해결:
- Prometheus 메트릭 수집
  - uncertain_payment_count
  - recovery_success_rate
- Grafana 대시보드
- 알림 설정 (UNCERTAIN 급증 시)


[5. 테스트 어려움]

문제:
- 모놀리스 의존으로 통합 테스트 복잡
- 타임아웃, 장애 시뮬레이션 어려움

해결:
- WireMock으로 모놀리스 목업
- Testcontainers로 Redis/MySQL 테스트
- Chaos Engineering (장애 주입 테스트)
```

---

## Q12. 결제 시스템에서 가장 중요하게 생각한 것은?

### 답변:

**데이터 정합성**입니다. 돈과 관련된 시스템에서 정합성은 절대적입니다.

```
[정합성이 깨지면?]
1. 돈 빠졌는데 결제 실패 처리 → 고객 손해
2. 돈 안 빠졌는데 결제 성공 처리 → 매장 손해
3. 이중 결제 → 고객 손해
4. 결제 누락 → 매장 손해

→ 신뢰 상실, 법적 문제, 서비스 종료

[정합성 보장 방법]

1. 멱등성
   - 같은 요청 여러 번 → 한 번만 처리
   - 네트워크 재시도에 안전

2. UNCERTAIN 상태
   - 불확실할 때 섣불리 판단 X
   - 나중에 정확히 확인

3. 복구 서비스
   - 10초마다 자동 확인
   - 비정상 상태 자동 정리

4. 서버 사이드 계산
   - 클라이언트 데이터 불신
   - 서버에서 직접 조회/계산

5. 트랜잭션 + 멱등성 조합
   - 트랜잭션: DB 내 원자성
   - 멱등성: 서비스 간 정합성

[트레이드오프]
성능 vs 정합성:
- 더 빠르게 할 수 있지만
- 정합성을 위해 검증 추가
- 결제 시스템에서는 정합성 우선!
```

---

## Q13. 실제로 발생했던 (또는 발생할 수 있는) 장애 시나리오는?

### 답변:

```
[시나리오 1: 모놀리스 GC 지연]

상황:
- 모놀리스 Full GC 발생 (3초 Stop-The-World)
- 그 동안 모든 요청 타임아웃

영향:
- 결제 캡처 타임아웃 (3초 설정)
- UNCERTAIN 상태 증가
- 고객에게 "잠시 후 다시 시도" 안내

복구:
- GC 끝나면 정상화
- 복구 서비스가 UNCERTAIN 처리
- 몇 분 내 정상 상태 복원

교훈:
- GC 튜닝 중요
- 타임아웃이 너무 짧으면 정상 GC에도 실패
- 적절한 균형 필요


[시나리오 2: 네트워크 파티션]

상황:
- QR 서버 ↔ 모놀리스 네트워크 단절
- 요청이 가지만 응답이 안 옴

영향:
- 모든 외부 호출 타임아웃
- Circuit Breaker OPEN
- 빠른 실패 반환

복구:
- 네트워크 복구 후 Circuit Breaker HALF_OPEN
- 테스트 요청 성공 시 CLOSED
- 정상 서비스 재개


[시나리오 3: 복구 서비스 무한 실패]

상황:
- 특정 Intent가 계속 복구 실패
- 모놀리스 데이터 불일치 또는 버그

영향:
- 10초마다 같은 Intent 복구 시도
- 로그 폭증
- 리소스 낭비

해결:
- 재시도 횟수 제한 (예: 최대 10회)
- 일정 횟수 초과 시 MANUAL_REVIEW 상태로 변경
- 운영자가 수동 확인


[시나리오 4: 캐시 대량 만료]

상황:
- 서버 재시작 후 캐시 비어있음
- 대량의 캐시 미스 → 모놀리스에 요청 폭주

영향:
- 모놀리스 과부하
- 응답 지연
- 연쇄 타임아웃

해결:
- 웜업 (서버 시작 시 주요 데이터 미리 캐싱)
- 캐시 TTL 분산 (동시 만료 방지)
- Rate Limiting
```
