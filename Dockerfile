# Build
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
# An archive or a Windows checkout loses the executable bit and may carry CRLF: fix both before running the wrapper.
RUN sed -i 's/\r$//' gradlew && chmod +x gradlew
RUN ./gradlew --no-daemon -q dependencies > /dev/null 2>&1 || true
COPY src ./src
RUN ./gradlew --no-daemon -q bootJar -x test

# Run
FROM eclipse-temurin:21-jre
RUN useradd --uid 10001 --create-home app && mkdir -p /data && chown app:app /data
USER app
WORKDIR /app
COPY --from=build /src/build/libs/*.jar /app/app.jar

# Inside the container the server listens on all interfaces; publish the port to 127.0.0.1 on the host.
ENV SERVER_ADDRESS=0.0.0.0 \
    SERVER_PORT=8765 \
    VKTEAMS_SESSION_FILE=/data/session.json \
    VKTEAMS_ZONE=Europe/Moscow

VOLUME ["/data"]
EXPOSE 8765

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
