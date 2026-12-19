# syntax=docker/dockerfile:1.7
# Production image: layered Spring Boot jar on a JRE, non-root.
# Local/e2e builds use Dockerfile.dev.
ARG JDK_IMAGE=eclipse-temurin:25.0.5.1_2-jdk-resolute
ARG JRE_IMAGE=eclipse-temurin:25.0.5.1_2-jre-resolute

FROM ${JDK_IMAGE} AS build
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src ./src
# Own wrapper cache: parallel builds must not unpack Maven into the same folder.
RUN --mount=type=cache,target=/root/.m2 \
    --mount=type=cache,id=mvnw-comment-service,target=/root/.m2/wrapper \
    chmod +x mvnw \
 && ./mvnw -B -q -DskipTests package \
 && cp target/*.jar app.jar \
 && java -Djarmode=tools -jar app.jar extract --layers --destination /extracted \
 && mkdir -p /extracted/dependencies /extracted/spring-boot-loader \
             /extracted/snapshot-dependencies /extracted/application

FROM ${JRE_IMAGE}
RUN groupadd --system --gid 10001 app \
 && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
# Least to most frequently changed, so a code change only ships the last layer.
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8084
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
