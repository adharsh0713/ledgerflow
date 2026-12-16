# LedgerFlow - multi-stage build for deployment (e.g. Antideploy).
# Build stage: Maven + JDK 17, package the Spring Boot jar.
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -B package -DskipTests

# Run stage: JRE only, run the jar. The platform sets $PORT and
# DATABASE_URL; the app reads both (see LedgerFlowApplication).
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
