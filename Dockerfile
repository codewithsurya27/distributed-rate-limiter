# Build stage: compile and package the gateway, the load test and the Spring Boot demo.
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# Copy the build definition first, so the Gradle and dependency downloads are cached until it changes.
COPY gradlew settings.gradle.kts ./
COPY gradle gradle
COPY core/build.gradle.kts core/
COPY gateway/build.gradle.kts gateway/
COPY loadtest/build.gradle.kts loadtest/
COPY spring-boot-starter/build.gradle.kts spring-boot-starter/
COPY examples/spring-demo/build.gradle.kts examples/spring-demo/
RUN ./gradlew --no-daemon --quiet help
COPY core core
COPY gateway gateway
COPY loadtest loadtest
COPY spring-boot-starter spring-boot-starter
COPY examples examples
RUN ./gradlew --no-daemon --quiet :gateway:jar :loadtest:jar :spring-demo:installDist

# Runtime stage: a JRE, the jars and the demo, running as a non-root user.
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --no-create-home gateway
WORKDIR /app
COPY --from=build /src/gateway/build/libs/gateway.jar /app/gateway.jar
COPY --from=build /src/loadtest/build/libs/loadtest.jar /app/loadtest.jar
COPY --from=build /src/examples/spring-demo/build/install/spring-demo /app/spring-demo
COPY config /app/config
USER gateway
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/gateway.jar"]
CMD ["/app/config/gateway.docker.properties"]
