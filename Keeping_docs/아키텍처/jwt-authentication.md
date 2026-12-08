---
title: JWT Authentication Architecture
tags: [아키텍처]
created: 2026-12-06
updated: 2026-12-06
---

# JWT Authentication Architecture

## Overview

QR Service는 모놀리스를 거치지 않고 JWT를 직접 검증합니다. 이를 통해 인증 처리 지연을 줄이고 모놀리스의 부하를 감소시킵니다.

```
변경 전: Client -> Nginx -> Monolith(검증) -> Nginx -> QR Service
변경 후: Client -> Nginx -> QR Service(직접 검증)
```

## JWT Configuration

모놀리스와 QR Service는 동일한 JWT 설정을 공유합니다:

| 설정 | 값 | 설명 |
|------|-----|------|
| `jwt.secret` | 환경변수 `JWT_SECRET` | HMAC-SHA256 서명 키 |
| `jwt.issuer` | `kakao-oauth2-jwt` | JWT 발급자 검증 |

## Authentication Flow

```
1. Client -> Nginx: Authorization: Bearer <token>
2. Nginx -> QR Service: Authorization 헤더 전달
3. QR Service: JwtAuthenticationFilter에서 토큰 검증
   - 서명 검증 (HMAC-SHA256)
   - 발급자(issuer) 검증
   - 만료 시간 검증
4. 검증 성공 -> SecurityContext에 Authentication 저장
5. Controller에서 @AuthenticationPrincipal로 사용자 정보 접근
```

## Key Components

### JwtProperties

```java
@ConfigurationProperties(prefix = "jwt")
public record JwtProperties(String secret, String issuer) {}
```

### JwtAuthenticationFilter

- `OncePerRequestFilter` 상속
- Authorization 헤더에서 Bearer 토큰 추출
- JWT 파싱 및 검증
- `SecurityContext`에 `Authentication` 저장

### UserPrincipal

```java
public record UserPrincipal(Long id, UserRole role) {}
```

### SecurityConfig

- CSRF 비활성화 (REST API)
- Stateless 세션
- 공개 경로: `/actuator/**`
- 역할 기반 접근 제어:
  - `/cpqr/*/initiate`: OWNER만 접근 가능
  - `/payments/*/approve`: CUSTOMER만 접근 가능

## Error Responses

| 상황 | HTTP Status | Code |
|------|-------------|------|
| 토큰 없음 | 401 | `UNAUTHORIZED` |
| 토큰 만료 | 401 | `ACCESS_TOKEN_EXPIRED` |
| 유효하지 않은 토큰 | 401 | `ACCESS_TOKEN_INVALID` |
| 권한 부족 | 403 | `FORBIDDEN` |

## Controller Usage

```java
@PostMapping
public ResponseEntity<?> createQr(
    @Valid @RequestBody QrCreateRequest request,
    @AuthenticationPrincipal UserPrincipal principal
) {
    Long userId = principal.id();
    UserRole role = principal.role();
    // ...
}
```

## Environment Variables

```yaml
# docker-compose.yml
services:
  monolith:
    environment:
      - JWT_SECRET=${JWT_SECRET}

  qr-service:
    environment:
      - JWT_SECRET=${JWT_SECRET}  # 동일한 값
```

```bash
# .env
JWT_SECRET=my-super-secret-key-at-least-256-bits-long
```

## Nginx Configuration

QR Service 경로는 `auth_request` 없이 Authorization 헤더만 전달:

```nginx
location /api/qr {
    proxy_pass http://qr-service;
    proxy_set_header Authorization $http_authorization;
    # ...
}
```
