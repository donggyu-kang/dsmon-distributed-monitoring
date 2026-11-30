FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package

# docker CLI + compose plugin (the tools drive the local Docker engine through the mounted socket)
FROM docker:27-cli AS dockercli

FROM eclipse-temurin:21-jdk-jammy
# tolerate a container clock that lags behind the package index dates
RUN printf 'Acquire::Check-Valid-Until "false";\nAcquire::Check-Date "false";\n' > /etc/apt/apt.conf.d/99no-date-check
COPY --from=dockercli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=dockercli /usr/local/libexec/docker/cli-plugins /usr/local/libexec/docker/cli-plugins
RUN apt-get update && apt-get install -y --no-install-recommends openssh-client fonts-noto-cjk poppler-utils \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /src/target/dsmon-tools.jar /app/dsmon-tools.jar
# headless Chromium + its system libraries for screenshots and PDF rendering
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1
RUN PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD= java -cp /app/dsmon-tools.jar com.microsoft.playwright.CLI install --with-deps chromium \
    && rm -rf /var/lib/apt/lists/*
ENV ROOT=/work API=http://collector:8080
WORKDIR /work
ENTRYPOINT ["java", "-jar", "/app/dsmon-tools.jar"]
