FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca

WORKDIR /app
COPY build/libs/app.jar app.jar

EXPOSE 8080
# Distroless has no shell, so exec form only. The JVM flags come from an argument file: jvm.args in
# helm/servicelinker/values.yaml in servicelinker-deployment-config, mounted from a ConfigMap.
# --enable-native-access: grpc-netty-shaded uses Unsafe/native on JDK 25; grant it to silence the startup warnings.
# MALLOC_ARENA_MAX caps the glibc malloc arenas. Tuned against common.container.memory in the
# servicelinker-deployment-config helm chart -- keep the two in sync.
ENV MALLOC_ARENA_MAX=2
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "@/etc/application-config/jvm.args", "-jar", "app.jar"]
