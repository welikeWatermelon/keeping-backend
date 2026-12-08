---
title: MSA 배포 트러블슈팅 가이드 (2026-03-18)
tags: [아카이브, history]
created: 2026-12-06
updated: 2026-12-06
---

# MSA 배포 트러블슈팅 가이드 (2026-03-18)

## 목차

1. [전체 아키텍처](#1-전체-아키텍처)
2. [배포 흐름](#2-배포-흐름)
3. [트러블슈팅 기록](#3-트러블슈팅-기록)
4. [CI/CD 구축](#4-cicd-구축)
5. [최종 설정 파일](#5-최종-설정-파일)

---

## 1. 전체 아키텍처

```
┌─────────────────────────────────────────────────────────────┐
│                         인터넷                               │
└─────────────────────────┬───────────────────────────────────┘
                          │
          ┌───────────────┴───────────────┐
          │                               │
          ▼                               ▼
┌─────────────────────┐       ┌─────────────────────┐
│  api.keeping.o-r.kr │       │  qr.keeping.o-r.kr  │
│   54.116.93.155     │       │   15.165.139.178    │
│      (EC2 #1)       │       │      (EC2 #2)       │
├─────────────────────┤       ├─────────────────────┤
│      Nginx          │       │      Nginx          │
│   (SSL/HTTPS)       │       │   (SSL/HTTPS)       │
├─────────────────────┤       ├─────────────────────┤
│     Monolith        │       │    QR Service       │
│     (:8080)         │       │     (:8082)         │
├─────────────────────┤       ├─────────────────────┤
│  MySQL   │  Redis   │       │  MySQL   │  Redis   │
│ (:3306)  │ (:6379)  │       │ (:3306)  │ (:6379)  │
└─────────────────────┘       └─────────────────────┘
```

### 서버 정보

| 구분 | EC2 #1 (Monolith) | EC2 #2 (QR Service) |
|------|-------------------|---------------------|
| Public IP | 54.116.93.155 | 15.165.139.178 |
| Private IP | 172.31.11.13 | 172.31.11.167 |
| 도메인 | api.keeping.o-r.kr | qr.keeping.o-r.kr |
| 포트 | 8080 | 8082 |

---

## 2. 배포 흐름

### 2.1 수동 배포 (초기 설정)

```bash
# 1. 로컬에서 Docker 이미지 빌드 (각 서비스는 독립 Gradle 프로젝트)
(cd monolith && ./gradlew clean build -x test)
(cd qr-service && ./gradlew clean build -x test)
docker build -t welikewatermelon/keeping-monolith:latest ./monolith
docker build -t welikewatermelon/keeping-qr-service:latest ./qr-service

# 2. Docker Hub에 Push
docker push welikewatermelon/keeping-monolith:latest
docker push welikewatermelon/keeping-qr-service:latest

# 3. EC2에서 Pull & 실행
docker-compose pull
docker-compose up -d
```

### 2.2 자동 배포 (CI/CD)

```
main 브랜치 Push
       ↓
GitHub Actions 트리거
       ↓
┌──────────────────────────────────────┐
│  deploy-monolith    deploy-qr-service │  (병렬 실행)
│       ↓                    ↓          │
│  Gradle 빌드          Gradle 빌드     │
│       ↓                    ↓          │
│  Docker Build        Docker Build     │
│       ↓                    ↓          │
│  Docker Push         Docker Push      │
│       ↓                    ↓          │
│  SSH → EC2 #1       SSH → EC2 #2     │
│  docker-compose     docker-compose    │
│  pull & up          pull & up         │
└──────────────────────────────────────┘
```

---

## 3. 트러블슈팅 기록

### 3.1 MySQL 연결 오류

#### 문제

```
Access denied for user 'root'@'172.18.0.4'
```

#### 원인

MySQL 컨테이너에서 root 사용자가 localhost에서만 접속 가능하도록 설정됨

#### 해결

docker-compose.yml에 `MYSQL_ROOT_HOST=%` 추가

```yaml
mysql:
  environment:
    - MYSQL_ROOT_PASSWORD=ssafy
    - MYSQL_ROOT_HOST=%  # 모든 호스트에서 접속 허용
```

---

### 3.2 환경변수 네이밍 불일치

#### 문제

```
Could not resolve placeholder 'spring.datasource.url'
```

#### 원인

application-prod.yml에서는 `${DB_URL}` 사용, docker-compose에서는 `SPRING_DATASOURCE_URL` 사용

#### 해결

Spring Boot 표준 환경변수 네이밍 사용:

```yaml
# 올바른 방식 (Spring Boot 자동 매핑)
- SPRING_DATASOURCE_URL=jdbc:mysql://...
- SPRING_DATASOURCE_USERNAME=root
- SPRING_DATASOURCE_PASSWORD=ssafy
```

---

### 3.3 DDL 검증 실패

#### 문제

```
Schema-validation: missing table [customer]
```

#### 원인

`ddl-auto: validate` 설정인데 테이블이 없음

#### 해결

환경변수로 ddl-auto 오버라이드:

```yaml
- SPRING_JPA_HIBERNATE_DDL_AUTO=update
```

---

### 3.4 EC2 메모리 부족 (QR Service)

#### 문제

t2.micro (1GB RAM)에서 MySQL + Redis + QR Service 실행 시 서버 응답 없음

#### 원인

메모리 부족으로 OOM Killer 발동

#### 해결

EC2 인스턴스 타입 업그레이드 (t2.small 이상 권장)

---

### 3.5 GitHub Actions - Docker Hub 인증 실패

#### 문제

```
unauthorized: incorrect username or password
```

#### 원인

Docker Hub 비밀번호가 잘못 설정됨

#### 해결

1. Docker Hub → Account Settings → Security → New Access Token
2. **Read, Write, Delete** 권한 선택 (중요!)
3. GitHub Secrets에 `DOCKER_PASSWORD`로 토큰 저장

---

### 3.6 GitHub Actions - SSH 타임아웃

#### 문제

```
dial tcp ***:22: i/o timeout
```

#### 원인

EC2 보안 그룹에서 SSH 포트(22)가 특정 IP만 허용

#### 해결

AWS EC2 → 보안 그룹 → 인바운드 규칙:

```
SSH | 22 | 0.0.0.0/0
```

(두 EC2 모두 설정 필요)

---

### 3.7 GitHub Actions - 빈 워크플로우 트리거

#### 문제

```
No event triggers defined in `on`
```

#### 원인

deploy.yml 파일이 전체 주석 처리되어 있지만 GitHub Actions가 파싱 시도

#### 해결

```bash
git rm .github/workflows/deploy.yml
git commit -m "chore: 사용하지 않는 deploy.yml 삭제"
git push
```

---

### 3.8 Docker Hub - Access Token 권한 부족

#### 문제

```
unauthorized: access token has insufficient scopes
```

#### 원인

Docker Hub Access Token 생성 시 Read-only로 생성

#### 해결

Docker Hub에서 **Read, Write, Delete** 권한으로 토큰 재생성

---

### 3.9 Spring Boot - 환경변수 누락 (연속 발생)

#### 문제

앱 시작 시 계속해서 다른 환경변수 누락 에러 발생:

```
Could not resolve placeholder 'fe.base-url'
Could not resolve placeholder 'app.kakao.logout-redirect-uri'
Could not resolve placeholder 'cloud.aws.credentials.access-key'
Could not resolve placeholder 'app.auth.redirect-path'
Could not resolve placeholder 'clova.ocr.url'
```

#### 원인

application-prod.yml이 gitignore되어 있고, 기존 설정 파일을 참조할 수 없음

#### 해결

코드베이스에서 모든 `@Value` 어노테이션 검색하여 필요한 환경변수 전체 목록 추출:

```bash
grep -r "@Value" monolith/src/main/java --include="*.java" | grep -oP '\$\{[^}]+\}'
```

전체 환경변수를 docker-compose.yml에 추가

---

## 4. CI/CD 구축

### 4.1 GitHub Secrets 설정

| Secret 이름 | 설명 |
|-------------|------|
| `DOCKER_USERNAME` | Docker Hub 사용자명 (welikewatermelon) |
| `DOCKER_PASSWORD` | Docker Hub Access Token (Read, Write, Delete 권한) |
| `EC2_HOST_MAIN` | Monolith EC2 IP (54.116.93.155) |
| `EC2_HOST_QR` | QR Service EC2 IP (15.165.139.178) |
| `EC2_USERNAME` | EC2 사용자명 (ec2-user) |
| `EC2_KEY` | EC2 SSH 프라이빗 키 (PEM 파일 전체 내용) |

### 4.2 워크플로우 파일

`.github/workflows/deploy-msa.yml`:

```yaml
name: Deploy MSA to EC2

on:
  push:
    branches: [ "main" ]
  workflow_dispatch:

jobs:
  deploy-monolith:
    runs-on: ubuntu-latest
    steps:
    - uses: actions/checkout@v4
    - uses: actions/setup-java@v4
      with:
        java-version: '21'
        distribution: 'temurin'
    - run: chmod +x monolith/gradlew
    - run: (cd monolith && ./gradlew clean build -x test -x contractTest)
    - uses: docker/login-action@v3
      with:
        username: ${{ secrets.DOCKER_USERNAME }}
        password: ${{ secrets.DOCKER_PASSWORD }}
    - run: |
        docker build -t ${{ secrets.DOCKER_USERNAME }}/keeping-monolith:latest ./monolith
        docker push ${{ secrets.DOCKER_USERNAME }}/keeping-monolith:latest
    - uses: appleboy/ssh-action@master
      with:
        host: ${{ secrets.EC2_HOST_MAIN }}
        username: ${{ secrets.EC2_USERNAME }}
        key: ${{ secrets.EC2_KEY }}
        script: |
          cd ~/keeping
          docker-compose pull monolith
          docker-compose up -d monolith
          docker image prune -f

  deploy-qr-service:
    runs-on: ubuntu-latest
    steps:
    # (유사한 구조)
```

### 4.3 EC2 보안 그룹 설정

인바운드 규칙:
| 유형 | 포트 | 소스 |
|------|------|------|
| SSH | 22 | 0.0.0.0/0 |
| HTTP | 80 | 0.0.0.0/0 |
| HTTPS | 443 | 0.0.0.0/0 |
| Custom TCP | 8080/8082 | 0.0.0.0/0 |

---

## 5. 최종 설정 파일

### 5.1 EC2 #1 docker-compose.yml (Monolith)

```yaml
services:
  mysql:
    image: mysql:8.0
    environment:
      - MYSQL_ROOT_PASSWORD=ssafy
      - MYSQL_ROOT_HOST=%
      - MYSQL_DATABASE=keeping
    ports:
      - "3306:3306"
    volumes:
      - mysql_data:/var/lib/mysql
    restart: unless-stopped

  redis:
    image: redis:7-alpine
    ports:
      - "6379:6379"
    restart: unless-stopped

  monolith:
    image: welikewatermelon/keeping-monolith:latest
    ports:
      - "8080:8080"
    environment:
      - SPRING_PROFILES_ACTIVE=prod
      - SPRING_DATASOURCE_URL=jdbc:mysql://mysql:3306/keeping?useSSL=false&serverTimezone=Asia/Seoul&characterEncoding=UTF-8&allowPublicKeyRetrieval=true
      - SPRING_DATASOURCE_USERNAME=root
      - SPRING_DATASOURCE_PASSWORD=ssafy
      - SPRING_DATA_REDIS_HOST=redis
      - SPRING_DATA_REDIS_PORT=6379
      - SPRING_JPA_HIBERNATE_DDL_AUTO=update
      - JWT_SECRET=NbPg+8/rCm9yW15pYbbOTXdg1QTPqDcRMA8oauseuOqzrAdkLMcXfmbMLkqt3tZ5HecMd5bnCscx4Iuo2EjnJA==
      - FE_BASE_URL=http://localhost:3000
      - APP_AUTH_REDIRECT_PATH=/auth/callback
      - APP_KAKAO_LOGOUT_REDIRECT_URI=https://api.keeping.o-r.kr
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_CLIENT_ID=temp-client-id
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_CLIENT_SECRET=temp-secret
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_REDIRECT_URI=https://api.keeping.o-r.kr/login/oauth2/code/kakao
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_SCOPE=profile_nickname,account_email
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_AUTHORIZATION_GRANT_TYPE=authorization_code
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_CLIENT_NAME=Kakao
      - SPRING_SECURITY_OAUTH2_CLIENT_REGISTRATION_KAKAO_CLIENT_AUTHENTICATION_METHOD=client_secret_post
      - SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KAKAO_AUTHORIZATION_URI=https://kauth.kakao.com/oauth/authorize
      - SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KAKAO_TOKEN_URI=https://kauth.kakao.com/oauth/token
      - SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KAKAO_USER_INFO_URI=https://kapi.kakao.com/v2/user/me
      - SPRING_SECURITY_OAUTH2_CLIENT_PROVIDER_KAKAO_USER_NAME_ATTRIBUTE=id
      - CLOUD_AWS_CREDENTIALS_ACCESS_KEY=temp-access-key
      - CLOUD_AWS_CREDENTIALS_SECRET_KEY=temp-secret-key
      - CLOUD_AWS_S3_BUCKET=temp-bucket
      - CLOUD_AWS_REGION_STATIC=ap-northeast-2
      - CLOVA_OCR_URL=https://temp-ocr-url.com
      - CLOVA_OCR_SECRET=temp-secret
      - CLOVA_OCR_TEMPLATE_IDS=temp-template
      - OPENAI_API_KEY=temp-key
      - OPENAI_API_URL=https://api.openai.com/v1/chat/completions
      - FCM_PROJECT_ID=temp-project
      - FCM_SERVICE_ACCOUNT_FILE=
      - INTERNAL_AUTH_TOKEN=internal-service-token-12345
      - QR_SERVICE_URL=http://172.31.11.167:8082
      - QR_SERVICE_WEBHOOK_ENABLED=true
      - PAYMENT_PROVIDER=toss
    depends_on:
      - mysql
      - redis
    restart: unless-stopped

volumes:
  mysql_data:
```

### 5.2 유용한 명령어

```bash
# EC2 접속
ssh -i "키파일.pem" ec2-user@IP주소

# 컨테이너 상태 확인
docker ps -a

# 실시간 로그 보기
docker logs -f 컨테이너명

# 컨테이너 재시작
docker-compose down
docker-compose up -d

# 이미지 새로 받기
docker-compose pull
docker-compose up -d

# Nginx 설정 테스트
sudo nginx -t
sudo systemctl reload nginx
```

---

## 6. 남은 작업

- [ ] 실제 카카오 OAuth 키 설정
- [ ] 실제 AWS S3 키 설정
- [ ] 실제 Clova OCR 키 설정
- [ ] 실제 OpenAI API 키 설정
- [ ] 실제 Firebase 설정
- [ ] 프론트엔드 배포 후 FE_BASE_URL 업데이트

---

## 7. 참고 링크

- [Docker Hub](https://hub.docker.com)
- [GitHub Actions 문서](https://docs.github.com/en/actions)
- [Nginx 설정 가이드](./260318/nginx학습.md)
- [내도메인한국](https://xn--220b31d95hq8o.xn--3e0b707e/) - 무료 도메인 발급

---

*작성일: 2026-03-18*
*최종 수정: 2026-03-19*
