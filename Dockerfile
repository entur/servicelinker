FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca

WORKDIR /app
COPY build/libs/app.jar app.jar

EXPOSE 8080
# Distroless has no shell, so exec form only. The memory and GC flags are JDK_JAVA_OPTIONS in
# helm/servicelinker/values.yaml in servicelinker-deployment-config.
# --enable-native-access: grpc-netty-shaded uses Unsafe/native on JDK 25; grant it to silence the startup warnings.
# MALLOC_ARENA_MAX caps the glibc malloc arenas, which kept freed memory from the OS (exit 137 in the nightly
# burst). Tuned against common.container.memory in servicelinker-deployment-config -- keep the two in sync.
ENV MALLOC_ARENA_MAX=2
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "app.jar"]
