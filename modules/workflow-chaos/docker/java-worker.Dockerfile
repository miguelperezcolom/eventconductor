# The campaign's Java remote worker (long-poll, SSE or gRPC delivery).
FROM eclipse-temurin:25-jre-alpine
WORKDIR /opt/app
COPY java-worker/target/workflow-chaos-java-worker-*.jar app.jar
RUN mkdir -p /data /defs
ENTRYPOINT ["java", "-jar", "app.jar"]
