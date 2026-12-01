# ---- Build stage -------------------------------------------------------------
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /app

# Resolve dependencies first so they're cached between source-only changes
COPY pom.xml .
RUN mvn -B -q dependency:go-offline

COPY src ./src
RUN mvn -B -q package -DskipTests

# ---- Runtime stage -----------------------------------------------------------
FROM eclipse-temurin:17-jre
WORKDIR /app

RUN useradd --system --uid 10001 hopsettle
COPY --from=build /app/target/*.jar app.jar
USER hopsettle

EXPOSE 8080
# H2 console is off by default in the container; pass -e H2_CONSOLE=true to enable.
ENV H2_CONSOLE=false \
    JAVA_OPTS="-XX:MaxRAMPercentage=75"

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
