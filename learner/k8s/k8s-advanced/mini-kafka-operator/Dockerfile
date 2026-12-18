FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/operator.jar /app/operator.jar
USER 10001
ENTRYPOINT ["java", "-jar", "/app/operator.jar"]
