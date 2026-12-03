# AWS 부하 테스트 실행 가이드

로컬 Docker 빌드부터 EC2 배포, k6 부하 테스트, 리소스 정리까지의 전 과정을 한 문서에 담는다. 소요 시간 대략 1시간, 비용 t3.medium 기준 시간당 약 $0.04.

---

## 1. 개요와 인스턴스 선택

Spring Boot + MySQL + Redis를 같이 올리려면 프리티어 t2.micro로는 부족하다. **t3.medium (2 vCPU, 4GB RAM)** 권장.

| 타입 | vCPU | RAM | $/시간 | 용도 |
|---|---|---|---|---|
| t3.small | 2 | 2 GB | $0.02 | 최소 사양 |
| **t3.medium** | 2 | 4 GB | $0.04 | **권장** |
| t3.large | 2 | 8 GB | $0.08 | 여유 있음 |

두 서비스를 각각 EC2로 띄우는 구성(EC2-A: qr-service, EC2-B: monolith)은 [../history/msa-migration-journey.md](../history/msa-migration-journey.md) 참고.

**필요한 것**: AWS 계정(결제카드), Docker Desktop, Docker Hub 계정, SSH 클라이언트, 로컬 k6.

---

## 2. 로컬에서 Docker 이미지 빌드

### 2.1 application.yml을 환경변수화

시크릿이 하드코딩돼 있으면 Docker Hub에 푸시했을 때 그대로 노출된다. 다음 값들을 반드시 환경변수 참조로 바꾼다.

```yaml
cloud:
  aws:
    credentials:
      access-key: ${AWS_ACCESS_KEY:}
      secret-key: ${AWS_SECRET_KEY:}
payment:
  toss:
    secret-key: ${TOSS_SECRET_KEY:}
app:
  auth:
    jwt:
      secret: ${JWT_SECRET:}
```

환경변수화 대상: AWS 키, Toss secret key, JWT secret, SMS, Clova OCR, OpenAI, Firebase.

### 2.2 JAR 빌드 + Docker 이미지

```bash
# monolith
(cd monolith && ./gradlew clean bootJar -x test)
docker build -t $DOCKER_USERNAME/keeping-backend:latest ./monolith

# qr-service
(cd qr-service && ./gradlew clean bootJar -x test)
docker build -t $DOCKER_USERNAME/keeping-qr-service:latest ./qr-service
```

빌드 시 OOM이 나면 `-Dorg.gradle.jvmargs="-Xmx512m"` 추가.

### 2.3 Docker Hub 푸시

```bash
docker login
docker push $DOCKER_USERNAME/keeping-backend:latest
docker push $DOCKER_USERNAME/keeping-qr-service:latest
```

---

## 3. EC2 인스턴스 구성

1. AWS 콘솔 → EC2 → **서울(ap-northeast-2)** 리전.
2. 인스턴스 시작:
   - AMI: Amazon Linux 2023
   - 타입: `t3.medium`
   - 키 페어: 새로 생성 (`.pem` 다운로드, 재다운 불가 — 안전 보관).
3. 보안 그룹 인바운드:

   | 유형 | 포트 | 소스 | 용도 |
   |---|---|---|---|
   | SSH | 22 | 내 IP | 접속 |
   | HTTP | 80 | 0.0.0.0/0 | Nginx 외부 노출 |
   | TCP | 8080 | 0.0.0.0/0 (선택) | 테스트 중 monolith 직접 접근 |

4. 스토리지 20 GiB gp3.
5. 퍼블릭 IPv4 자동 할당 ON.
6. 인스턴스 시작 후 퍼블릭 IP 기록.

### SSH

```bash
chmod 400 keeping-loadtest-key.pem
ssh -i keeping-loadtest-key.pem ec2-user@<PUBLIC_IP>
```

Windows PowerShell에서는 `icacls`로 권한 제한 (열어두면 SSH가 거부).

---

## 4. EC2에 Docker / Compose / Git 설치

```bash
sudo yum update -y
sudo yum install -y docker git
sudo systemctl enable --now docker
sudo usermod -aG docker ec2-user
exit   # 권한 적용 위해 재접속
ssh -i ... ec2-user@<PUBLIC_IP>

# docker compose v2 플러그인
sudo mkdir -p /usr/local/lib/docker/cli-plugins
sudo curl -SL https://github.com/docker/compose/releases/latest/download/docker-compose-linux-x86_64 \
  -o /usr/local/lib/docker/cli-plugins/docker-compose
sudo chmod +x /usr/local/lib/docker/cli-plugins/docker-compose

docker --version && docker compose version
```

---

## 5. 환경 변수와 docker-compose

`~/app/`에서 작업.

```bash
mkdir -p ~/app && cd ~/app
```

### 5.1 `.env`

```bash
cat > .env <<'EOF'
DOCKER_USERNAME=your_dockerhub_id
MYSQL_ROOT_PASSWORD=keeping_test
MYSQL_DATABASE=keeping
JWT_SECRET=$(openssl rand -base64 64)
TOSS_SECRET_KEY=test_sk_xxxxxxxxxxxx
INTERNAL_AUTH_TOKEN=internal-service-token-12345
FE_BASE_URL=http://localhost:3030
EOF
chmod 600 .env
```

### 5.2 `docker-compose.yml` (두 서비스 + DB + Redis + Nginx)

기본 구성은 리포의 `backend/docker-compose.msa.yml`을 그대로 SCP 전송해서 쓰면 된다.

```bash
scp -i keeping-loadtest-key.pem backend/docker-compose.msa.yml ec2-user@<PUBLIC_IP>:~/app/
scp -i keeping-loadtest-key.pem -r backend/gateway ec2-user@<PUBLIC_IP>:~/app/
```

---

## 6. 배포

```bash
cd ~/app

docker compose -f docker-compose.msa.yml pull   # 이미지 내려받기
docker compose -f docker-compose.msa.yml up -d  # 백그라운드 실행
docker compose -f docker-compose.msa.yml ps

# 헬스체크
curl http://localhost/health          # Nginx
curl http://localhost:8080/actuator/health
curl http://localhost:8082/actuator/health  # qr-service (expose만 돼 있으면 ssh 내부에서만 가능)
```

로그 감시는 별도 탭에서:

```bash
docker compose -f docker-compose.msa.yml logs -f
docker stats --no-stream
```

---

## 7. 부하 테스트 실행 (k6)

### 로컬 k6 설치

```bash
# macOS
brew install k6
# Windows (choco)
choco install k6
# Linux
sudo apt install k6
```

### 리포의 k6 스크립트

`backend/k6/` 에 시나리오 스크립트들이 있다. 대표:

- `prepayment.js` — 선결제 기본 시나리오
- `prepayment_reserve_test.js` — 예약 단계 breakpoint
- `prepayment_reserve_steady.js` — 정상 부하
- `prepayment_reserve_confirm_e2e.js` — 예약부터 승인까지 E2E

### 실행

```bash
EC2_IP=<퍼블릭 IP>

# Smoke
k6 run -e BASE_URL="http://$EC2_IP" backend/k6/prepayment/prepayment.js

# 결과 JSON 저장
k6 run -e BASE_URL="http://$EC2_IP" \
       --out json=results/ec2-test.json \
       backend/k6/prepayment/prepayment_reserve_steady.js
```

부하 테스트 중 EC2 SSH 세션에서 `docker stats`로 CPU/메모리 감시. Prometheus/Grafana를 함께 띄우면 시각화까지 가능.

---

## 8. 결과 수집 (Prometheus + Grafana, 선택)

`backend/monitoring/` 의 `prometheus.yml`을 참고해 모니터링 컨테이너를 추가.

```yaml
prometheus:
  image: prom/prometheus:latest
  ports: ["9090:9090"]
  volumes:
    - ./monitoring/prometheus.yml:/etc/prometheus/prometheus.yml

grafana:
  image: grafana/grafana:latest
  ports: ["3000:3000"]
  environment:
    GF_SECURITY_ADMIN_PASSWORD: admin
```

기본 대시보드 예시는 `backend/monitoring/` 내부에 함께 관리. 중요 지표는 [../patterns/observability.md](../patterns/observability.md) 참고.

---

## 9. 리소스 정리

### 재사용 예정이면 **중지**

```
AWS 콘솔 → 인스턴스 → 인스턴스 중지
```

- 컴퓨팅 요금 0, EBS 요금만 월 약 $2.
- 재시작 시 퍼블릭 IP가 바뀌므로 새 IP로 SSH.

### 완전 삭제는 **종료**

```
AWS 콘솔 → 인스턴스 → 인스턴스 종료
```

모든 EBS 데이터 삭제. **복구 불가**.

### 예산 알람

AWS Billing → Budgets → $5 정도로 설정하고 80% 도달 시 메일 알림.

---

## 10. 문제 해결

| 증상 | 원인 / 해결 |
|---|---|
| SSH "Permission denied" | `.pem` 파일 권한이 열려 있음. `chmod 400` 또는 Windows `icacls` |
| SSH "Connection timed out" | 보안 그룹에서 내 IP로 SSH가 허용돼 있는지 확인. 공인 IP가 바뀌면 다시 추가 |
| 컨테이너 502/503 | `docker compose logs <svc>` — 대부분 MySQL이 아직 준비 안 된 상태. 헬스체크 대기 |
| OOM Kill | `JAVA_OPTS` 의 `-Xmx`를 낮추거나 t3.large로 업그레이드 |
| `/api/loadtest/*`가 401 | `LOADTEST_BACKDOOR_ENABLED=true` 와 k6 스크립트의 인증 헤더 확인 |
| Nginx 502 | monolith/qr-service 컨테이너가 `keeping-network`에 같이 있는지 |
| 느린 응답 | `docker stats` 로 CPU/RAM 포화 여부 확인. Redis/MySQL에도 healthcheck가 실패하는지 |

---

## 11. 체크리스트

- [ ] 이미지 2개 Docker Hub에 푸시
- [ ] EC2 t3.medium 기동
- [ ] Docker / Compose 설치
- [ ] `.env`, `docker-compose.msa.yml`, `gateway/nginx.conf` 업로드
- [ ] `docker compose up -d` 헬스 OK
- [ ] k6 smoke 성공
- [ ] 타겟 시나리오 실행 + JSON 결과 저장
- [ ] Grafana / CloudWatch 지표 확인
- [ ] 인스턴스 중지 또는 종료
- [ ] 예산 알람 확인

---

## 관련 문서

- 관측성 스택: [../patterns/observability.md](../patterns/observability.md)
- 실제 분리 구성: [../history/msa-migration-journey.md](../history/msa-migration-journey.md)
- 실행 환경: [./docker-compose.md](./docker-compose.md)
