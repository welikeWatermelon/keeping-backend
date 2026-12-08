---
title: Nginx 게이트웨이
tags: [아키텍처]
created: 2026-12-06
updated: 2026-12-06
---

# Nginx 게이트웨이

## 1. 역할

`nginx/nginx.conf`는 단일 진입점으로 다음 세 가지를 담당한다.

1. **경로 기반 라우팅** — `/api/qr`, `/cpqr/*/initiate`, `/payments/*/approve`, `/api/payments/intent/*` 는 `qr-service:8081`로, 나머지는 `monolith:8080`으로.
2. **`/internal/*` 외부 차단** — 403 Forbidden을 Nginx 레벨에서 즉시 반환.
3. **인증 불필요 경로 분리** — 로그인·OAuth·헬스체크는 JWT 없이 통과.

JWT 검증은 Nginx에서 수행하지 않고 각 서비스가 **직접 검증**한다. Nginx는 `Authorization` 헤더를 투명하게 전달하는 역할만 한다.

## 2. 라우팅 규칙 (실제 `nginx/nginx.conf` 기준)

| 경로 | 인증 | 대상 | 비고 |
|---|---|---|---|
| `/health` | - | Nginx 자체 응답 | "OK" (200) |
| `/internal/*` | - | **403 차단** | 외부에서 내부 API 접근 불가 |
| `/auth/login` | - | monolith | OAuth 진입 |
| `/auth/refresh` | - | monolith | Refresh 쿠키 전달 |
| `/auth/logout` | - | monolith | Refresh 쿠키 전달 |
| `/oauth2` | - | monolith | OAuth2 콜백 |
| `/login/oauth2` | - | monolith | OAuth2 시작 |
| `/api/loadtest` | backdoor | monolith | `X-LoadTest-Auth` 전달 |
| `/api/qr` | JWT | qr-service | 10s connect / 30s read |
| `/cpqr/{id}/initiate` | JWT | qr-service | `Authorization` + `Idempotency-Key` 전달 |
| `/payments/{id}/approve` | JWT | qr-service | `Authorization` + `Idempotency-Key` 전달 |
| `/api/payments/intent/{id}` | JWT | qr-service | 의도 상세 조회 |
| `/api/*` | JWT | monolith | 일반 API |
| `/` 기타 | - | monolith | 기본 라우팅 |

## 3. 보안

### 3.1 `/internal/*` 차단

```nginx
location /internal {
    default_type application/json;
    return 403 '{"error": "Forbidden", "message": "Internal API access denied"}';
}
```

외부에서 오는 `/internal/*`은 백엔드까지 도달하지 않고 Nginx에서 즉시 차단된다. 내부 서비스 간 호출은 같은 Docker network 안에서 직접 오가므로 Nginx를 거치지 않는다.

### 3.2 HTTPS 정책

현재 `listen 80`만 구성되어 있고 TLS 인증서·설정이 없다. 프로덕션에서는 상위 **ALB / CloudFront**가 TLS termination을 맡고 Nginx는 평문 HTTP로 받는 구조를 가정한다. Nginx에서 직접 HTTPS를 처리하려면 다음과 같은 블록이 필요하다 (현재 미적용):

```nginx
server {
    listen 443 ssl http2;
    ssl_certificate     /etc/nginx/certs/server.crt;
    ssl_certificate_key /etc/nginx/certs/server.key;
    ssl_protocols       TLSv1.2 TLSv1.3;
}
server { listen 80; return 301 https://$host$request_uri; }
```

### 3.3 JWT 검증 위임

- Nginx는 JWT를 파싱하거나 검증하지 않는다.
- `proxy_set_header Authorization $http_authorization;` 으로 원본 헤더 전달만 수행.
- monolith / qr-service가 **동일 `JWT_SECRET`·issuer(`kakao-oauth2-jwt`)**로 각자 검증.

## 4. 타임아웃·버퍼

qr-service로 라우팅되는 모든 블록에 공통 타임아웃이 설정되어 있다.

```nginx
proxy_connect_timeout 10s;
proxy_read_timeout    30s;
```

- **연결 타임아웃 10초**: 서비스 cold start 또는 네트워크 일시 지연 허용.
- **응답 대기 30초**: QR·결제 처리(PIN 검증 + 자금 캡처 + 알림)의 최대 허용.

버퍼 설정은 별도로 명시하지 않았으므로 Nginx 기본값을 사용한다.

### 로그 형식

```nginx
log_format main '$remote_addr - [$time_local] "$request" '
                '$status $body_bytes_sent '
                'upstream: $upstream_addr';
access_log /var/log/nginx/access.log main;
error_log  /var/log/nginx/error.log  warn;
```

`upstream: $upstream_addr` 기록으로 어느 업스트림(`monolith` or `qr-service`)으로 라우팅됐는지 확인 가능.

## 5. 운영

### 설정 검증·리로드

```bash
# 문법 검사
docker exec keeping-nginx nginx -t

# 무중단 리로드 (conf 수정 후)
docker exec keeping-nginx nginx -s reload
```

### 로그 확인

```bash
docker exec keeping-nginx tail -f /var/log/nginx/access.log
docker exec keeping-nginx tail -f /var/log/nginx/error.log | grep -i error
```

### 헬스체크

`docker-compose.yml`에서 Nginx 컨테이너 헬스체크는 `wget -qO- http://localhost/health` 로 정의되어 있다.

## 6. 자주 겪는 문제

| 증상 | 점검 |
|---|---|
| 502 Bad Gateway | 업스트림(monolith/qr-service) 컨테이너 상태 |
| 504 Gateway Timeout | `proxy_read_timeout` vs 업스트림 처리 시간 |
| 403 (의도치 않게) | 의도된 경로가 `/internal` 패턴에 잘못 매칭됐는지 |
| JWT 인증 실패 | `proxy_set_header Authorization $http_authorization` 확인 |
| 쿠키 미전달 | `proxy_set_header Cookie $http_cookie` (auth/refresh·logout에만 설정됨) |

## 7. 관련 문서

- 실제 설정: `../../nginx/nginx.conf`
- 내부 통신 전반: [[service-communication]]
- 인증 상세: [[jwt-authentication]]
