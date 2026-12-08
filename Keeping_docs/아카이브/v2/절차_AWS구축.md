---
title: AWS 구축 절차서 — 처음부터
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# AWS 구축 절차서 — 처음부터

> 대상: AWS 계정만 있고 나머지는 아무것도 없는 상태
> 목표: EC2 3대 + 네트워크 + Docker까지. 여기까지 끝나면 배포로 넘어간다.
> 소요: 처음이면 약 1~1.5시간

각 단계 끝에 **✅ 확인** 이 있다. 그게 통과해야 다음으로 간다.

---

## ⚠️ 시작 전 — 가장 흔한 사고 두 가지

**1. 리전(Region)**
콘솔 **우상단**에 지역 이름이 있다. 이게 다르면 방금 만든 리소스가 목록에 안 보인다.
**모든 작업 전에 "아시아 태평양(서울) ap-northeast-2"인지 확인한다.**

**2. 켜두고 잊어버리기**
EC2는 켜져 있는 시간만큼 과금된다. 아래 §1에서 예산 알림부터 건다.

---

## 1. 예산 알림 (5분) — 건너뛰지 말 것

1. 콘솔 우상단 계정 이름 → **결제 및 비용 관리(Billing and Cost Management)**
2. 왼쪽 **예산(Budgets)** → **예산 생성**
3. 템플릿 사용 → **월별 비용 예산**
4. 예산 금액 **$30**, 이메일 주소 입력
5. 생성

**✅ 확인:** 예산 목록에 방금 만든 항목이 보인다.

> 이 측정은 다 합쳐 하루 $4 정도다. $30 알림이면 뭔가 잘못됐을 때 확실히 걸린다.

---

## 2. 키 페어 만들기 (5분)

SSH로 서버에 들어갈 때 쓰는 열쇠 파일이다.

1. 콘솔 검색창에 **EC2** → EC2 대시보드
2. 왼쪽 메뉴 **네트워크 및 보안 → 키 페어**
3. 우상단 **키 페어 생성**

| 항목 | 값 |
|---|---|
| 이름 | `keeping-key` |
| 키 페어 유형 | RSA |
| 프라이빗 키 파일 형식 | **.pem** |

4. **키 페어 생성** → `keeping-key.pem`이 자동 다운로드된다

**⚠️ 이 파일은 다시 못 받는다.** 잃어버리면 서버에 못 들어간다. 안전한 폴더로 옮겨 둔다. (예: `C:\Projects\keeping\.secrets\`)

Windows에서 권한 조이기 — PowerShell에서:

```powershell
cd C:\Projects\keeping\.secrets
icacls .\keeping-key.pem /inheritance:r
icacls .\keeping-key.pem /grant:r "$env:USERNAME:(R)"
```

**✅ 확인:** `icacls .\keeping-key.pem` 을 실행했을 때 본인 계정만 목록에 나온다.

> 권한을 안 조이면 나중에 ssh가 `UNPROTECTED PRIVATE KEY FILE` 오류로 거부한다.

---

## 3. 보안그룹 3개 만들기 (15분)

서버 앞의 방화벽이다. **기본은 전부 차단**이고, 여기서 연 것만 통한다.

### 3-1. 빈 껍데기 3개 먼저

규칙끼리 서로를 참조하기 때문에, 먼저 3개를 만들고 나서 규칙을 넣는다.

EC2 → **네트워크 및 보안 → 보안 그룹** → **보안 그룹 생성** (3번 반복)

| 보안 그룹 이름 | 설명 | VPC |
|---|---|---|
| `keeping-main-sg` | monolith EC2 | 기본 VPC (하나만 있을 것) |
| `keeping-payment-sg` | qr EC2 | 〃 |
| `keeping-loadgen-sg` | 부하생성기 EC2 | 〃 |

인바운드 규칙은 **비워둔 채로** 생성한다.

### 3-2. 규칙 넣기

각 보안그룹을 클릭 → **인바운드 규칙** 탭 → **인바운드 규칙 편집** → **규칙 추가**

> **요령:** 소스 칸에 IP 대신 **다른 보안그룹**을 지정할 수 있다.
> 소스 유형을 "사용자 지정"으로 두고 검색창에 `sg-` 를 치면 보안그룹 목록이 뜬다.
> 이렇게 하면 서버 IP를 몰라도 되고, IP가 바뀌어도 규칙이 안 깨진다.

**`keeping-main-sg`**

| 유형 | 포트 | 소스 | 왜 |
|---|---|---|---|
| SSH | 22 | **내 IP** | 내가 접속 |
| 사용자 지정 TCP | 80 | `keeping-loadgen-sg` | k6 부하 |
| 사용자 지정 TCP | 80 | **내 IP** | 수동 확인 |
| 사용자 지정 TCP | **8080** | `keeping-payment-sg` | **qr → monolith 내부 호출** |
| 사용자 지정 TCP | **8080** | `keeping-loadgen-sg` | Prometheus가 `/actuator/prometheus` 수집 |

**`keeping-payment-sg`**

| 유형 | 포트 | 소스 |
|---|---|---|
| SSH | 22 | 내 IP |
| 사용자 지정 TCP | 80 | `keeping-loadgen-sg` |
| 사용자 지정 TCP | 80 | 내 IP |
| 사용자 지정 TCP | **8081** | `keeping-main-sg` |
| 사용자 지정 TCP | **8081** | `keeping-loadgen-sg` |

**`keeping-loadgen-sg`**

| 유형 | 포트 | 소스 |
|---|---|---|
| SSH | 22 | 내 IP |
| 사용자 지정 TCP | 3000 | 내 IP |
| 사용자 지정 TCP | 9090 | 내 IP |

### 3-3. 절대 열지 않는 것

**3306(MySQL), 6379(Redis)를 어디에도 열지 않는다.**
compose가 이 포트를 서버 바깥에 노출(`ports: "3306:3306"`)하고 있어서, **보안그룹이 유일한 방어선**이다.
여기서 실수하면 DB가 인터넷에 그대로 공개된다.

**✅ 확인:** 세 보안그룹의 인바운드 규칙에 3306, 6379, 그리고 `0.0.0.0/0`이 **하나도 없다.**

> **나중에 접속이 갑자기 안 되면** 집/카페 공인 IP가 바뀐 것이다. 규칙의 "내 IP"를 다시 잡아준다.
>
> **측정이 끝나면** 8080/8081의 `keeping-loadgen-sg` 규칙은 지운다. loadgen이 `/internal/*`을 직접 부를 수 있는 상태이기 때문이다. (측정 중에는 Prometheus 수집을 위해 필요하다.)

---

## 4. EC2 3대 만들기 (20분)

EC2 → **인스턴스** → **인스턴스 시작**. 아래 표대로 **3번 반복**한다.

| | ① keeping-monolith | ② keeping-qr | ③ keeping-loadgen |
|---|---|---|---|
| 이름 | `keeping-monolith` | `keeping-qr` | `keeping-loadgen` |
| AMI | **Amazon Linux 2023** | 〃 | 〃 |
| 아키텍처 | x86_64 | 〃 | 〃 |
| 인스턴스 유형 | **t3.medium** | **t3.small** | **t3.medium** |
| 키 페어 | `keeping-key` | 〃 | 〃 |
| 보안 그룹 | **기존 보안 그룹 선택** → `keeping-main-sg` | `keeping-payment-sg` | `keeping-loadgen-sg` |
| 스토리지 | **30** GiB gp3 | **30** GiB gp3 | **20** GiB gp3 |
| 퍼블릭 IP 자동 할당 | **활성화** | **활성화** | **활성화** |

### 반드시 지킬 것 2개

**(1) 3대를 같은 서브넷(같은 가용영역)에 만든다.**
네트워크 설정에서 **서브넷**을 "기본 설정 없음"으로 두지 말고, ①에서 고른 서브넷을 ②③에도 똑같이 지정한다.
다른 AZ에 흩어지면 네트워크 지연이 측정에 섞이고 AZ 간 전송 요금이 붙는다.

**(2) 퍼블릭 IP 자동 할당을 끄지 않는다.** 끄면 SSH로 못 들어간다.

### 만든 뒤 IP를 기록한다 (산출물 필수)

인스턴스 목록에서 각 인스턴스를 클릭하면 **퍼블릭 IPv4 주소**와 **프라이빗 IPv4 주소**가 보인다.

| 이름 | 퍼블릭 IP (SSH용) | 프라이빗 IP (**설정에 넣을 값**) |
|---|---|---|
| keeping-monolith | | |
| keeping-qr | | |
| keeping-loadgen | | |

> **중지했다 켜면 퍼블릭 IP는 바뀌고 프라이빗 IP는 그대로다.**
> 우리 설정은 전부 프라이빗 IP 기반이라 서비스는 안 깨진다. SSH 주소만 다시 확인하면 된다.

**✅ 확인:** 인스턴스 3개가 모두 **실행 중**, 상태 검사 **2/2 통과**.

---

## 5. 접속 + Docker 설치 (20분, 3대 공통)

PowerShell에서:

```powershell
cd C:\Projects\keeping\.secrets
ssh -i .\keeping-key.pem ec2-user@<퍼블릭IP>
```

처음 접속 시 `Are you sure you want to continue connecting?` → `yes`

접속되면 3대 모두에서 아래를 실행한다:

```bash
sudo dnf update -y
sudo dnf install -y docker git

sudo systemctl enable --now docker
sudo usermod -aG docker ec2-user

# docker compose 플러그인
sudo mkdir -p /usr/local/lib/docker/cli-plugins
sudo curl -SL https://github.com/docker/compose/releases/latest/download/docker-compose-linux-x86_64 \
  -o /usr/local/lib/docker/cli-plugins/docker-compose
sudo chmod +x /usr/local/lib/docker/cli-plugins/docker-compose

exit    # usermod 반영을 위해 반드시 재접속
```

재접속 후:

**✅ 확인:**

```bash
docker ps                # 권한 오류 없이 빈 목록이 나오면 성공
docker compose version   # v2.x.x
```

### 5-1. loadgen에만 추가 — k6

```bash
sudo dnf install -y https://dl.k6.io/rpm/repo.rpm
sudo dnf install -y k6
```

**✅ 확인:** `k6 version`

### 5-2. monolith / loadgen에만 추가 — 빌드용 JDK

이미지를 EC2에서 직접 빌드한다 (§6 참조).

```bash
sudo dnf install -y java-21-amazon-corretto-devel
java -version    # openjdk version "21..."
```

### 5-3. 서로 통하는지 확인

monolith EC2에서:

```bash
ping -c 2 <qr 프라이빗 IP>
```

qr EC2에서:

```bash
ping -c 2 <monolith 프라이빗 IP>
```

**✅ 확인:** 양쪽 다 응답이 온다. (ICMP는 기본 VPC 안에서는 보통 통한다. 안 되면 보안그룹의 "모든 ICMP - IPv4"를 잠시 열어 확인하고 다시 닫는다.)

---

## 6. Docker 이미지 빌드 — Docker Hub를 쓰지 않는 이유

**Docker Hub에 올리지 않는다.**

무료 플랜은 **비공개 저장소가 1개**뿐이라 이미지 2개 중 하나는 공개가 된다. 그런데
`monolith/src/main/resources/application-prod.yml` 에 **Kakao OAuth client-secret과 JWT 기본 시크릿이 하드코딩**되어 있다.
이미지를 공개로 올리면 그게 그대로 유출된다. **계정 하나 아끼려다 크리덴셜을 잃는다.**

→ **각 EC2에서 소스를 직접 빌드**하고, compose가 참조하는 태그를 로컬에 만든다.
`.env`의 `DOCKER_USERNAME=keeping` 으로 두면 compose는 `keeping/keeping-monolith:latest`를 찾는데,
로컬에 같은 태그가 있으면 **pull 없이 그대로 쓴다.**

### monolith EC2에서

```bash
cd ~
git clone <저장소 URL> keeping        # 또는 이미 있다면 git pull
cd ~/keeping/backend

(cd monolith && ./gradlew clean bootJar -x test)
docker build -t keeping/keeping-monolith:latest ./monolith
```

**✅ 확인:** `docker images | grep keeping-monolith`

### qr EC2에서 — 빌드 전 임시 스왑 필요

t3.small은 메모리가 2GB라 Gradle 빌드가 메모리 부족으로 죽을 수 있다.
**빌드 동안만** 스왑을 붙이고, **빌드가 끝나면 반드시 끈다.**

```bash
# 임시 스왑 2GB
sudo dd if=/dev/zero of=/swapfile bs=1M count=2048
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile

cd ~/keeping/backend
(cd qr-service && ./gradlew clean bootJar -x test)
docker build -t keeping/keeping-qr-service:latest ./qr-service

# ⚠️ 측정 전에 반드시 스왑 해제
sudo swapoff /swapfile
sudo rm /swapfile
free -h    # Swap 이 0B 여야 한다
```

**왜 스왑을 반드시 끄나:** 스왑이 켜져 있으면 메모리 압박이 디스크로 흘러가서 **GC 압박과 OOM이 지표에 안 잡힌다.**
"무엇이 먼저 천장을 치는가"를 재는 측정에서 천장 하나를 가려버리는 셈이다.

**✅ 확인:** `docker images | grep keeping-qr-service` 그리고 `free -h`의 Swap이 `0B`

---

## 7. 여기까지 끝나면

- [ ] 예산 알림 설정됨
- [ ] `keeping-key.pem` 안전한 곳에 보관, 권한 조임
- [ ] 보안그룹 3개, 3306/6379/0.0.0.0/0 없음
- [ ] EC2 3대 실행 중, 같은 서브넷, IP 표 기록됨
- [ ] 3대 모두 `docker ps` 정상
- [ ] loadgen에 k6 설치됨
- [ ] 이미지 2개 빌드됨, qr의 스왑 해제됨

**→ 다음은 배포다.** `deploy/monolith`, `deploy/qr-service`, `deploy/nginx`, `deploy/monitoring` 각각의
`.env.example`을 `.env`로 복사해 채우고 기동한다. 값 채우는 법은 `계획_인프라측정.md` §4.1에 있다.

---

## 8. 측정 안 할 때는 반드시 중지

EC2 → 인스턴스 3개 선택 → **인스턴스 상태 → 인스턴스 중지**

- **중지(Stop)**: 요금 거의 0 (EBS만 하루 약 $0.3). 데이터 유지. 다시 시작 가능. ← 이걸 쓴다
- **종료(Terminate)**: **삭제**. 되돌릴 수 없다. ← 측정이 완전히 끝나기 전엔 누르지 않는다

중지 후 다시 켤 때:
1. 퍼블릭 IP가 바뀌었으니 SSH 주소를 다시 확인
2. 프라이빗 IP는 그대로라 `.env`는 안 고쳐도 된다
3. `docker compose up -d` (restart 정책상 대개 자동 기동된다)
