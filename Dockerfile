FROM node:24.19.0-bookworm-slim@sha256:a9f5f7c91a432850b2a8a7797adf5eadb6c733ceed61167806cee7ea7fbc29df AS frontend
WORKDIR /build
COPY frontend/package*.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY frontend/index.html frontend/vite.config.ts frontend/tsconfig.json ./
COPY frontend/src/ ./src/
RUN npm run build

FROM eclipse-temurin:25.0.5.1_2-jdk-noble@sha256:e1a6ad3d4280bd8c0e501c240b51c85534caf2322a2ae9156fc64ed263f3892f AS backend
WORKDIR /build
# The wrapper needs unzip to verify the pinned ZIP rather than downloading a tarball.
RUN apt-get update && apt-get install -y --no-install-recommends unzip && apt-get clean
COPY backend/.mvn/ .mvn/
COPY --chmod=755 backend/mvnw ./
COPY backend/pom.xml ./
COPY backend/src/main/ src/main/
COPY --from=frontend /build/dist/ src/main/resources/static/
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp package

FROM eclipse-temurin:25.0.5.1_2-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
WORKDIR /app
RUN install -d -o 10001 -g 10001 /app/files
COPY --from=backend /build/target/backend.jar /app/backend.jar
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/backend.jar"]
