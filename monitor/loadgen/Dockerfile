FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/loadgen.jar /app/loadgen.jar
ENV JAVA_TOOL_OPTIONS="-Xmx128m"
CMD ["java", "-jar", "/app/loadgen.jar"]
