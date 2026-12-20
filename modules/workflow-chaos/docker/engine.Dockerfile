# The embedded chaos engine (engine-app). PropertiesLauncher jar: LOADER_PATH adds the Oracle driver.
FROM eclipse-temurin:25-jre-alpine
WORKDIR /opt/app
COPY engine-app/target/workflow-chaos-engine-*.jar app.jar
RUN mkdir -p /data /defs
ENTRYPOINT ["java", "-jar", "app.jar"]
