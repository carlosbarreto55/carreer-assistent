# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -Dmaven.test.skip=true package

FROM eclipse-temurin:17-jre-noble
ENV PLAYWRIGHT_BROWSERS_PATH=/opt/playwright
COPY --from=build /build/target/job-agent.jar /app/job-agent.jar
# openssh-client: apply -> remote server. socat: apply -> server on the same machine.
RUN apt-get update \
 && apt-get install -y --no-install-recommends openssh-client socat \
 && java -cp /app/job-agent.jar com.microsoft.playwright.CLI install --with-deps --only-shell chromium \
 && rm -rf /var/lib/apt/lists/* /tmp/*
RUN (userdel -r ubuntu 2>/dev/null || true) && useradd --uid 1000 --create-home agent \
 && install -d -o agent -g agent /app/data /app/config
# Must come after the install: otherwise Playwright downloads every browser at startup.
ENV PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1
USER agent
WORKDIR /app
ENTRYPOINT ["java", "-jar", "/app/job-agent.jar"]
