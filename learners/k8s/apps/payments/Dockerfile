# Build stage: Maven and a full JDK. Dependencies first, so code changes reuse the cached layer (Deck 2).
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# Run stage: only a JRE and the jar.
FROM eclipse-temurin:21-jre-alpine
ARG APP_VERSION=2.4
ENV APP_VERSION=$APP_VERSION JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Dsun.net.inetaddr.ttl=5"
RUN addgroup -S app && adduser -S app -G app
WORKDIR /app
COPY --from=build /src/target/payments.jar app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
