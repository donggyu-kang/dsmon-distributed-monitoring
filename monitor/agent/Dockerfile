FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package

FROM eclipse-temurin:21-jre
# nsenter (util-linux) + tcpdump: the only external tools; they are used to read packets inside a container netns
RUN apt-get update && apt-get install -y --no-install-recommends tcpdump util-linux \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/target/agent.jar /app/agent.jar
ENV JAVA_TOOL_OPTIONS="-Xms16m -Xmx96m -Xss256k -XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=24m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 -XX:-UsePerfData -XX:MaxHeapFreeRatio=30 -XX:MinHeapFreeRatio=10"
CMD ["java", "-jar", "/app/agent.jar"]
