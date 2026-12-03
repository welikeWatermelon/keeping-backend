FROM eclipse-temurin:21-jre

WORKDIR /app

# HEALTHCHECK에 필요한 curl 설치
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# 힙덤프/GC 로그 출력 디렉터리 (호스트 볼륨으로 마운트해 컨테이너가 죽어도 남긴다)
# 이 이미지는 root 로 실행되므로 별도 chown 불필요.
RUN mkdir -p /dumps

COPY build/libs/*.jar app.jar

ENV SPRING_PROFILES_ACTIVE=docker
ENV JAVA_OPTS="-Xms256m -Xmx768m -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/dumps -Xlog:gc*,gc+heap=debug:file=/dumps/gc.log:time,uptime,level,tags:filecount=5,filesize=20m"
ENV TZ=Asia/Seoul

EXPOSE 8081

HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \
  CMD curl -f http://localhost:8081/actuator/health || exit 1

ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -Dspring.profiles.active=$SPRING_PROFILES_ACTIVE -jar /app/app.jar"]
