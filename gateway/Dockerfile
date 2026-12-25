# API de entrada da horta. No Railway: Root Directory = /gateway.
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/target/plant-monitor-gateway.jar .
# Pouca memória basta: o gateway só repassa pedidos.
CMD ["java", "-Xmx128m", "-jar", "plant-monitor-gateway.jar"]
