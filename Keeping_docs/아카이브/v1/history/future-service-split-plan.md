---
title: MSA 서비스 분리 계획
tags: [아카이브, history]
created: 2026-12-06
updated: 2026-12-06
---

# MSA 서비스 분리 계획

## 개요

모놀리식 백엔드를 6개의 마이크로서비스로 분리하는 계획

---

## 서비스 구성 (6개)

| 서비스 | 테이블 수 | 주요 책임 |
|--------|----------|----------|
| User Service | 3 | 인증, 사용자 관리 |
| Wallet Service | 10 | 지갑, 그룹, 충전 |
| Payment Service | 6 | QR 결제, 거래 내역 |
| Store Service | 3 | 매장, 메뉴 관리 |
| Notification Service | 2 | 푸시 알림 |
| Support Service | 1 | 찜, OCR |

---

## 1. User Service (사용자 관리)

### 책임

- 고객/점주 회원 정보 관리
- OAuth2 (Kakao) 인증 처리
- JWT 토큰 발급/검증
- PIN 인증 관리

### DB 테이블

| 테이블명 | 엔티티 | 설명 |
|---------|--------|------|
| customers | Customer | 고객 정보 |
| owners | Owner | 점주 정보 |
| customer_pin_auth | CustomerPinAuth | PIN 인증 |
| outbox_events | OutboxEvent | 이벤트 발행 |

### 외부 의존성

- 없음 (완전 독립)

### 발행 이벤트

- `CustomerNameChanged` - 고객 이름 변경 시

### 장애 영향

- 로그인/회원가입 불가
- 다른 서비스는 JWT 검증만으로 동작 가능

---

## 2. Wallet Service (지갑 & 그룹 & 충전)

### 책임

- 개인/그룹 지갑 관리
- 지갑 잔액 조회 및 관리
- 그룹 생성/멤버 관리/초대/탈퇴
- 모임장 위임, 모임원 내보내기
- 선불 충전 처리 (Toss Payments 연동)
- 충전 보너스 정책 관리
- Lot 기반 잔액 추적 (FIFO)

### DB 테이블

| 테이블명 | 엔티티 | 설명 |
|---------|--------|------|
| wallets | Wallet | 지갑 (개인/그룹) |
| wallet_store_balances | WalletStoreBalance | 가게별 잔액 |
| wallet_store_lot | WalletStoreLot | 충전 Lot (FIFO) |
| wallet_lot_moves | WalletLotMove | Lot 변동 이력 |
| groups | Group | 모임 |
| group_members | GroupMember | 모임원 |
| group_add_requests | GroupAddRequest | 가입 신청 |
| payment_reservations | PaymentReservation | 충전 예약 (토스) |
| charge_bonus | ChargeBonus | 충전 보너스 정책 |
| outbox_events | OutboxEvent | 이벤트 발행 |

### 외부 참조 (ID만)

| 필드 | 참조 서비스 | 스냅샷 |
|------|------------|--------|
| customerId | User Service | - |
| storeId | Store Service | storeNameSnapshot |
| transactionId | Payment Service | - |

### 외부 API

- Toss Payments (충전)

### 발행 이벤트

- `GroupDisbandInitiated` - 그룹 해산 시작
- `WalletCharged` - 충전 완료

### 구독 이벤트

- `CustomerNameChanged` → GroupMember.customerNameSnapshot 동기화
- `StoreNameChanged` → WalletStoreBalance.storeNameSnapshot 동기화

### 장애 영향

- 결제 불가 (잔액 조회/차감 불가)
- 그룹 기능 불가
- User, Store, Notification은 정상

---

## 3. Payment Service (결제 처리)

### 책임

- QR 토큰 생성/관리 (CPQR)
- PaymentIntent 생성/승인
- 멱등성 키 관리
- 결제 내역 조회 (Transaction)
- 결제 취소 처리
- 정산 작업 관리

### DB 테이블

| 테이블명 | 엔티티 | 설명 |
|---------|--------|------|
| payment_intent | PaymentIntent | 결제 의도 |
| qr_token | QrToken | QR 토큰 |
| transactions | Transaction | 거래 내역 |
| transaction_items | TransactionItem | 거래 품목 |
| settlement_tasks | SettlementTask | 정산 작업 |
| idempotency_keys | IdempotencyKey | 멱등성 키 |
| outbox_events | OutboxEvent | 이벤트 발행 |

### 외부 참조 (ID만)

| 필드 | 참조 서비스 | 스냅샷 |
|------|------------|--------|
| customerId | User Service | - |
| walletId | Wallet Service | - |
| storeId | Store Service | - |
| menuId | Store Service | menuNameSnapshot, menuPriceSnapshot |

### 외부 API

- 없음 (QR 결제는 자체 처리)

### 발행 이벤트

- `PaymentCompleted` - 결제 완료
- `PaymentCanceled` - 결제 취소

### 구독 이벤트

- `WalletBalanceUpdated` (optional)

### 장애 영향

- QR 결제 불가
- 거래 내역 조회 불가
- Wallet 충전은 정상

---

## 4. Store Service (매장 관리)

### 책임

- 매장 등록/수정/삭제
- 메뉴 및 카테고리 관리
- 매장 검색 및 조회
- 매장 이미지 관리 (S3 연동)

### DB 테이블

| 테이블명 | 엔티티 | 설명 |
|---------|--------|------|
| stores | Store | 매장 |
| menus | Menu | 메뉴 |
| categories | MenuCategory | 메뉴 카테고리 |
| outbox_events | OutboxEvent | 이벤트 발행 |

### 외부 참조 (ID만)

| 필드 | 참조 서비스 |
|------|------------|
| ownerId | User Service |

### 외부 API

- AWS S3 (이미지)
- Naver Clova OCR (사업자등록증)

### 발행 이벤트

- `StoreNameChanged` - 가게 이름 변경 시

### 구독 이벤트

- 없음

### 장애 영향

- 매장/메뉴 조회 불가
- 결제는 스냅샷으로 정상 동작

---

## 5. Notification Service (알림)

### 책임

- FCM 푸시 알림 발송
- 이벤트 기반 알림 처리
- FCM 토큰 관리
- 알림 히스토리 관리

### DB 테이블

| 테이블명 | 엔티티 | 설명 |
|---------|--------|------|
| notifications | Notification | 알림 히스토리 |
| fcm_tokens | FcmToken | FCM 토큰 |
| outbox_events | OutboxEvent | 이벤트 발행 |

### 외부 참조 (ID만)

| 필드 | 참조 서비스 |
|------|------------|
| customerId | User Service |
| ownerId | User Service |

### 외부 API

- Firebase Cloud Messaging

### 발행 이벤트

- 없음

### 구독 이벤트

- 모든 알림성 이벤트 (결제, 그룹 초대 등)

### 장애 영향

- 푸시 알림 불가
- 핵심 비즈니스에 영향 없음

---

## 6. Support Service (부가 기능)

### 책임

- 매장 찜 기능 (추가/제거/조회)
- 사업자등록증 OCR 처리 (Naver Clova)

### DB 테이블

| 테이블명 | 엔티티 | 설명 |
|---------|--------|------|
| store_favorites | StoreFavorite | 찜 |

### 외부 참조 (ID만)

| 필드 | 참조 서비스 |
|------|------------|
| customerId | User Service |
| storeId | Store Service |

### 외부 API

- Naver Clova OCR

### 발행/구독 이벤트

- 없음

### 장애 영향

- 찜 기능 불가
- OCR 불가
- 핵심 비즈니스에 영향 없음

---

## 서비스 간 의존성

```
                    ┌──────────────┐
                    │    User      │
                    │   Service    │
                    └──────┬───────┘
                           │ customerId, ownerId
           ┌───────────────┼───────────────┐
           │               │               │
           ▼               ▼               ▼
    ┌──────────────┐ ┌──────────────┐ ┌──────────────┐
    │    Wallet    │ │   Payment    │ │    Store     │
    │   Service    │◄┼──────────────┤ │   Service    │
    └──────┬───────┘ │  walletId    │ └──────┬───────┘
           │         │  transactionId        │
           │         └──────────────┘        │
           │ storeId                         │ ownerId
           └─────────────────────────────────┘
                           │
           ┌───────────────┼───────────────┐
           │               │               │
           ▼               ▼               ▼
    ┌──────────────┐ ┌──────────────┐ ┌──────────────┐
    │ Notification │ │   Support    │ │   Outbox     │
    │   Service    │ │   Service    │ │  (각 서비스) │
    └──────────────┘ └──────────────┘ └──────────────┘
```

---

## MSA 전환 시 필요한 변경

### 1. FK → ID 참조 변환

| 현재 | 변경 후 | 위치 |
|------|---------|------|
| `WalletLotMove.transaction` (FK) | `transactionId` (Long) | Wallet Service |

**현재:**

```java
@ManyToOne(fetch = FetchType.LAZY, optional = false)
@JoinColumn(name = "transaction_id", nullable = false)
private Transaction transaction;
```

**변경 후:**

```java
@Column(name = "transaction_id", nullable = false)
private Long transactionId;
```

### 2. 스냅샷 필드 (이미 완료)

| 테이블 | 스냅샷 필드 | 동기화 이벤트 |
|--------|------------|--------------|
| WalletStoreBalance | storeNameSnapshot | StoreNameChanged |
| GroupMember | customerNameSnapshot | CustomerNameChanged |
| TransactionItem | menuNameSnapshot, menuPriceSnapshot | 생성 시점 저장 |

### 3. Outbox 테이블 (각 서비스별)

각 서비스의 DB에 outbox_events 테이블 생성

---

## 장애 격리 매트릭스

| 장애 서비스 | User | Wallet | Payment | Store | Notification | Support |
|------------|------|--------|---------|-------|--------------|---------|
| User 장애 | ❌ | ⚠️ | ⚠️ | ⚠️ | ⚠️ | ⚠️ |
| Wallet 장애 | ✅ | ❌ | ❌ | ✅ | ✅ | ✅ |
| Payment 장애 | ✅ | ✅ | ❌ | ✅ | ✅ | ✅ |
| Store 장애 | ✅ | ✅ | ⚠️ | ❌ | ✅ | ⚠️ |
| Notification 장애 | ✅ | ✅ | ✅ | ✅ | ❌ | ✅ |
| Support 장애 | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ |

- ✅ 정상 동작
- ⚠️ 부분 기능 제한 (스냅샷/캐시로 동작)
- ❌ 서비스 불가

---

## 전체 테이블 매핑 (25개 + outbox)

| # | 테이블명 | 엔티티 | 서비스 |
|---|---------|--------|--------|
| 1 | customers | Customer | User |
| 2 | owners | Owner | User |
| 3 | customer_pin_auth | CustomerPinAuth | User |
| 4 | wallets | Wallet | Wallet |
| 5 | wallet_store_balances | WalletStoreBalance | Wallet |
| 6 | wallet_store_lot | WalletStoreLot | Wallet |
| 7 | wallet_lot_moves | WalletLotMove | Wallet |
| 8 | groups | Group | Wallet |
| 9 | group_members | GroupMember | Wallet |
| 10 | group_add_requests | GroupAddRequest | Wallet |
| 11 | payment_reservations | PaymentReservation | Wallet |
| 12 | charge_bonus | ChargeBonus | Wallet |
| 13 | payment_intent | PaymentIntent | Payment |
| 14 | qr_token | QrToken | Payment |
| 15 | transactions | Transaction | Payment |
| 16 | transaction_items | TransactionItem | Payment |
| 17 | settlement_tasks | SettlementTask | Payment |
| 18 | idempotency_keys | IdempotencyKey | Payment |
| 19 | stores | Store | Store |
| 20 | menus | Menu | Store |
| 21 | categories | MenuCategory | Store |
| 22 | notifications | Notification | Notification |
| 23 | fcm_tokens | FcmToken | Notification |
| 24 | store_favorites | StoreFavorite | Support |
| 25 | outbox_events | OutboxEvent | (각 서비스별) |

---

## 구현 순서 (권장)

### Phase 1: 인프라 준비

1. 각 서비스별 프로젝트 생성
2. API Gateway 설정
3. Service Discovery (Eureka/Consul)
4. Config Server

### Phase 2: User Service 분리

- 가장 독립적인 서비스
- 다른 서비스에서 참조만 받음

### Phase 3: Store Service 분리

- User 다음으로 독립적
- ownerId만 외부 참조

### Phase 4: Notification Service 분리

- Fire-and-forget 방식
- 이벤트 구독 기반

### Phase 5: Support Service 분리

- 가장 작은 서비스
- 독립적으로 동작

### Phase 6: Payment Service 분리

- Transaction 관련 로직 분리
- Idempotency 처리

### Phase 7: Wallet Service 분리 (마지막)

- 가장 복잡한 서비스
- 마지막에 분리

---

## 참고

- 작성일: 2026-01-29
- 기반 문서: phase-0-decoupling.md
- 상태: 계획 수립 완료
