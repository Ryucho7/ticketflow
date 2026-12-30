# 로컬과 Kubernetes에서 빌드한 동일 JAR을 일반 사용자로 기동한다.
FROM eclipse-temurin:21-jre-alpine
COPY build/libs/ticketflow.jar /app.jar
USER 10001
ENTRYPOINT ["java","-Xmx400m","-XX:ActiveProcessorCount=2","-jar","/app.jar"]
