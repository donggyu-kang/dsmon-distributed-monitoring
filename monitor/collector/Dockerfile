FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/collector.jar /app/collector.jar
ENV DB_PATH=/data/monitor.db STATIC_DIR=/app/static JAVA_TOOL_OPTIONS="-Xmx768m"
VOLUME /data
EXPOSE 8080
CMD ["java", "-jar", "/app/collector.jar"]
