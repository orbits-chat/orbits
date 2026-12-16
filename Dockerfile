# The JVM build runs on the build machine's own architecture; only the final image is per platform.
FROM --platform=$BUILDPLATFORM gradle:9.9.4-jdk21 AS build
WORKDIR /src
COPY . .
RUN gradle --no-daemon -q :server:installDist

FROM eclipse-temurin:21-jre
ARG VERSION=dev
ENV ORBITS_VERSION=$VERSION
COPY --from=build /src/server/build/install/server /app
EXPOSE 8080
ENTRYPOINT ["/app/bin/server"]
