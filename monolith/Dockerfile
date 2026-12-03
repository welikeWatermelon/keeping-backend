# ==========================================
# Keeping Backend Dockerfile
# ==========================================
# 사용법:
# 1. 빌드: ./gradlew clean bootJar -x test
# 2. 이미지 생성: docker build -t username/keeping-backend:latest .
# 3. 실행: docker-compose up -d
# ==========================================

# Java 21 JRE 사용 (JDK보다 이미지 크기 작음)
FROM eclipse-temurin:21-jre

# 작업 디렉토리 설정
WORKDIR /app

# HEALTHCHECK에 필요한 curl 설치 (temurin:21-jre 기본 이미지에 없을 수 있음)
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# 힙덤프/GC 로그 출력 디렉터리 (호스트 볼륨으로 마운트해 컨테이너가 죽어도 남긴다)
# 이 이미지는 root 로 실행되므로 별도 chown 불필요.
RUN mkdir -p /dumps

# JAR 파일 복사
COPY build/libs/*.jar app.jar

# 환경변수 기본값
ENV SPRING_PROFILES_ACTIVE=prod
ENV JAVA_OPTS="-Xms512m -Xmx1536m -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/dumps -Xlog:gc*,gc+heap=debug:file=/dumps/gc.log:time,uptime,level,tags:filecount=5,filesize=20m"
ENV TZ=Asia/Seoul

# 포트 노출
EXPOSE 8080

# 헬스체크
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD curl -f http://localhost:8080/actuator/health || exit 1

# 애플리케이션 실행
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -Dspring.profiles.active=$SPRING_PROFILES_ACTIVE -jar /app/app.jar"]