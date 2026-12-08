---
title: 05. Docker Compose로 전체 실행
tags: [운영]
created: 2026-12-06
updated: 2026-12-06
---

# 05. Docker Compose로 전체 실행

## Docker Compose란?

### 간단 설명

```
Docker       = 컨테이너 1개 실행
Docker Compose = 컨테이너 여러 개를 한 번에 실행

우리 서비스 구성:
1. Nginx (API Gateway)
2. Monolith (기존 Spring Boot)
3. QR-Payment (새 Spring Boot)
4. MySQL
5. Redis

이걸 하나씩 docker run 할 수 없으니까
docker-compose.yml에 다 적어두고 한 번에 실행!
```

---

## docker-compose.yml 전체 설명

```yaml
# docker-compose.yml (루트 디렉토리)

version: '3.8'
# Docker Compose 파일 버전 (최신은 3.8)

services:
  # ==========================================
  # 1. Nginx (API Gateway)
  # ==========================================
  nginx:
    image: nginx:alpine
    # nginx:alpine = 가벼운 Nginx 이미지 (약 5MB)

    container_name: nginx
    # 컨테이너 이름 고정 (없으면 랜덤)

    ports:
      - "80:80"
    # 호스트의 80번 포트 → 컨테이너의 80번 포트
    # http://localhost:80 → nginx 컨테이너

    volumes:
      - ./nginx/nginx.conf:/etc/nginx/nginx.conf:ro
    # ./nginx/nginx.conf 파일을
    # 컨테이너의 /etc/nginx/nginx.conf로 마운트
    # :ro = read-only (컨테이너가 수정 못함)

    depends_on:
      - monolith
      - qr-service
    # monolith와 qr-service가 먼저 시작된 후 시작
    # (완전히 준비됨을 보장하지는 않음, 단순 순서만)

    networks:
      - keeping-network
    # 같은 네트워크에 있어야 서로 통신 가능

    restart: unless-stopped
    # 컨테이너가 죽으면 자동 재시작
    # (수동으로 stop한 경우 제외)

  # ==========================================
  # 2. 기존 모놀리스 서버
  # ==========================================
  monolith:
    image: ${DOCKER_USERNAME}/keeping-backend:latest
    # 환경변수에서 Docker Hub 사용자명 읽음
    # 예: welikewatermelon/keeping-backend:latest

    container_name: monolith

    # 포트 매핑 (외부 노출 안 함)
    # Nginx를 통해서만 접근
    expose:
      - "8080"
    # expose vs ports:
    # - expose: 같은 네트워크 내에서만 접근 가능
    # - ports: 호스트(외부)에서도 접근 가능

    environment:
      - SPRING_PROFILES_ACTIVE=docker
      # application-docker.yml 사용

      - MYSQL_HOST=mysql
      # 컨테이너 이름 = 호스트명
      # mysql 컨테이너의 IP를 Docker가 자동 연결

      - MYSQL_PORT=3306
      - MYSQL_DATABASE=${MYSQL_DATABASE}
      - MYSQL_ROOT_PASSWORD=${MYSQL_ROOT_PASSWORD}

      - REDIS_HOST=redis
      - REDIS_PORT=6379

      - JWT_SECRET=${JWT_SECRET}
      - TOSS_SECRET_KEY=${TOSS_SECRET_KEY}

    depends_on:
      mysql:
        condition: service_healthy
      redis:
        condition: service_started
    # mysql이 healthy 상태가 될 때까지 대기
    # (healthcheck 통과 필요)

    networks:
      - keeping-network

    restart: unless-stopped

    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:8080/actuator/health"]
      interval: 30s
      timeout: 10s
      retries: 3
      start_period: 60s
    # 30초마다 헬스체크, 3번 실패하면 unhealthy

  # ==========================================
  # 3. 새로운 QR-Payment 서비스
  # ==========================================
  qr-service:
    build:
      context: ./qr-service
      dockerfile: Dockerfile
    # 로컬에서 빌드 (이미지 없으면)

    # 또는 이미지 사용:
    # image: ${DOCKER_USERNAME}/qr-service:latest

    container_name: qr-service

    expose:
      - "8081"
    # 8081 포트 (모놀리스와 다름!)

    environment:
      - SPRING_PROFILES_ACTIVE=docker

      - REDIS_HOST=redis
      - REDIS_PORT=6379

      - JWT_SECRET=${JWT_SECRET}
      # 모놀리스와 같은 JWT 시크릿!

      - MONOLITH_URL=http://monolith:8080
      # ACL이 모놀리스를 호출할 주소

    depends_on:
      - redis
      - monolith
    # Redis와 모놀리스가 준비된 후 시작

    networks:
      - keeping-network

    restart: unless-stopped

    healthcheck:
      test: ["CMD", "curl", "-f", "http://localhost:8081/actuator/health"]
      interval: 30s
      timeout: 10s
      retries: 3
      start_period: 40s
    # QR 서비스는 가벼워서 40초면 충분

  # ==========================================
  # 4. MySQL 데이터베이스
  # ==========================================
  mysql:
    image: mysql:8.0

    container_name: mysql

    ports:
      - "3306:3306"
    # 외부에서 DB 접근 허용 (개발용)
    # 프로덕션에서는 expose만 사용!

    environment:
      - MYSQL_ROOT_PASSWORD=${MYSQL_ROOT_PASSWORD}
      - MYSQL_DATABASE=${MYSQL_DATABASE}
      - TZ=Asia/Seoul
    # 한국 시간대

    volumes:
      - mysql-data:/var/lib/mysql
    # 데이터 영속화 (컨테이너 삭제해도 데이터 유지)

      - ./init.sql:/docker-entrypoint-initdb.d/init.sql
    # 초기화 SQL (테이블 생성 등)

    command:
      - --character-set-server=utf8mb4
      - --collation-server=utf8mb4_unicode_ci
    # 한글 지원

    networks:
      - keeping-network

    restart: unless-stopped

    healthcheck:
      test: ["CMD", "mysqladmin", "ping", "-h", "localhost"]
      interval: 10s
      timeout: 5s
      retries: 5
      start_period: 30s

  # ==========================================
  # 5. Redis 캐시
  # ==========================================
  redis:
    image: redis:7-alpine

    container_name: redis

    ports:
      - "6379:6379"

    volumes:
      - redis-data:/data
    # 데이터 영속화

    command: redis-server --appendonly yes
    # AOF 모드로 데이터 저장 (재시작해도 유지)

    networks:
      - keeping-network

    restart: unless-stopped

    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 10s
      timeout: 5s
      retries: 5

# ==========================================
# 네트워크 설정
# ==========================================
networks:
  keeping-network:
    driver: bridge
    # bridge = 기본 네트워크 드라이버
    # 같은 네트워크 안에서는 컨테이너 이름으로 통신 가능

# ==========================================
# 볼륨 설정 (데이터 저장소)
# ==========================================
volumes:
  mysql-data:
    # MySQL 데이터 저장
  redis-data:
    # Redis 데이터 저장
```

---

## 환경변수 파일 (.env)

```bash
# .env (docker-compose.yml과 같은 위치)

# Docker Hub
DOCKER_USERNAME=welikewatermelon

# MySQL
MYSQL_ROOT_PASSWORD=1234
MYSQL_DATABASE=keeping

# JWT (모놀리스와 QR 서비스가 공유!)
JWT_SECRET=NbPg+8/rCm9yW15pYbbOTXdg1QTPqDcRMA8oauseuOqzrAdkLMcXfmbMLkqt3tZ5HecMd5bnCscx4Iuo2EjnJA==

# Toss 결제 (모놀리스용)
TOSS_SECRET_KEY=test_sk_Gv6LjeKD8aBnMEWAZA0Y3wYxAdXy
```

---

## 실행 명령어

### 전체 시작

```bash
# 모든 서비스 시작 (백그라운드)
docker compose up -d

# 로그 보면서 시작 (디버깅용)
docker compose up
```

### 상태 확인

```bash
# 컨테이너 상태
docker compose ps

# 예상 출력:
# NAME          STATUS          PORTS
# nginx         Up (healthy)    0.0.0.0:80->80/tcp
# monolith      Up (healthy)    8080/tcp
# qr-service    Up (healthy)    8081/tcp
# mysql         Up (healthy)    0.0.0.0:3306->3306/tcp
# redis         Up (healthy)    0.0.0.0:6379->6379/tcp
```

### 로그 확인

```bash
# 모든 서비스 로그
docker compose logs -f

# 특정 서비스만
docker compose logs -f qr-service
docker compose logs -f nginx
```

### 개별 서비스 재시작

```bash
# QR 서비스만 재시작
docker compose restart qr-service

# Nginx 설정 리로드 (중단 없음!)
docker compose exec nginx nginx -s reload
```

### 전체 중지/삭제

```bash
# 중지 (컨테이너 유지)
docker compose stop

# 중지 + 컨테이너 삭제 (볼륨 유지)
docker compose down

# 중지 + 컨테이너 + 볼륨 삭제 (완전 초기화)
docker compose down -v
```

---

## 서비스 빌드

### QR 서비스 처음 빌드

```bash
# 빌드 후 시작
docker compose up -d --build qr-service

# 빌드만
docker compose build qr-service
```

### 모놀리스 이미지 업데이트

```bash
# 최신 이미지 pull
docker compose pull monolith

# 재시작
docker compose up -d monolith
```

---

## 네트워크 통신 확인

### 컨테이너 간 통신 테스트

```bash
# nginx에서 monolith 호출
docker compose exec nginx wget -qO- http://monolith:8080/actuator/health

# nginx에서 qr-service 호출
docker compose exec nginx wget -qO- http://qr-service:8081/actuator/health

# qr-service에서 monolith 호출 (ACL 테스트)
docker compose exec qr-service curl http://monolith:8080/actuator/health
```

### 외부에서 접근 테스트

```bash
# Gateway를 통해 모놀리스
curl http://localhost/actuator/health

# Gateway를 통해 QR (Canary에 따라 분배됨)
curl http://localhost/api/qr
```

---

## 문제 해결

### 컨테이너가 안 뜰 때

```bash
# 로그 확인
docker compose logs qr-service

# 일반적인 문제:
# 1. 포트 충돌 → 이미 사용 중인 포트
# 2. 환경변수 누락 → .env 파일 확인
# 3. 이미지 없음 → docker compose build 실행
```

### 서비스 간 통신 안 될 때

```bash
# 네트워크 확인
docker network ls
docker network inspect keeping-backend_keeping-network

# DNS 확인 (컨테이너 이름으로 찾아지는지)
docker compose exec nginx nslookup monolith
```

### 볼륨 문제

```bash
# 볼륨 목록
docker volume ls

# 볼륨 삭제 (데이터 초기화)
docker volume rm keeping-backend_mysql-data
```

---

## 다음 단계

Docker Compose 이해했으니:
1. [06-canary-deployment.md](./06-canary-deployment.md) - 실제 Canary 배포 진행
