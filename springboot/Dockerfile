# syntax=docker/dockerfile:1
# ---- build: Maven + JDK 21 on Alpine ----
FROM docker.io/library/maven:3.9-eclipse-temurin-21-alpine AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B -DskipTests package && cp target/zatca-signing-service-*.jar /app.jar

# ---- runtime: JRE 21 on Alpine ----
FROM docker.io/library/eclipse-temurin:21-jre-alpine
RUN addgroup -S app && adduser -S -G app -u 10001 app && mkdir -p /app/data && chown -R app:app /app
WORKDIR /app
COPY --from=build --chown=app:app /app.jar /app/app.jar
USER app
# Keys are mounted at runtime (-v ./keys/dev:/keys:ro); production: one CSID per EGS unit from a secret store.
ENV PORT=8080 \
    ZATCA_DEVICE_CERT=file:/keys/cert.pem \
    ZATCA_DEVICE_KEY=file:/keys/private-key.pem \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
