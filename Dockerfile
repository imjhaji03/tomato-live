# syntax=docker/dockerfile:1.12.1
FROM eclipse-temurin:21-jdk-noble@sha256:94b1944cddd1829ecf6adec6f7b0dd9eb8727320d91309cf053ee9429baf5630 AS build
WORKDIR /workspace
# Keep the wrapper on the checksummed ZIP distribution instead of its tar fallback.
RUN apt-get update && apt-get install -y --no-install-recommends unzip
COPY --chmod=755 mvnw .
COPY .mvn/wrapper/maven-wrapper.properties .mvn/wrapper/
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -itr dependency:go-offline
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -itr -DskipTests package && \
    cp target/tomato-live-*.jar application.jar && \
    java -Djarmode=tools -jar application.jar extract --layers --destination layers

# Optional runner for developers without a host JDK. Never used by the runtime.
FROM build AS test-runner
COPY src/test src/test
CMD ["./mvnw", "-B", "-ntp", "-itr", "verify"]

FROM eclipse-temurin:21-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7
WORKDIR /app
ENV TZ=UTC APP_PORT=8080
COPY --from=build /workspace/layers/dependencies/ ./
COPY --from=build /workspace/layers/spring-boot-loader/ ./
COPY --from=build /workspace/layers/snapshot-dependencies/ ./
COPY --from=build /workspace/layers/application/ ./
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=4 \
    CMD ["bash", "-ec", "exec 3<>/dev/tcp/127.0.0.1/$APP_PORT; printf 'GET /actuator/health HTTP/1.0\\r\\n\\r\\n' >&3; read -r proto code rest <&3; test \"$code\" = 200"]
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-Duser.timezone=UTC", "-jar", "application.jar"]
