FROM gcr.io/distroless/java25-debian13:nonroot@sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca

WORKDIR /app
COPY build/libs/app.jar app.jar

EXPOSE 8080
# Distroless has no shell, so exec form only. The base image sets ENTRYPOINT ["java", "-jar"],
# which would swallow the JVM flags, so override it with the full command.
# --enable-native-access: grpc-netty-shaded uses Unsafe/native on JDK 25; grant it to silence the startup warnings.
# Memory: MaxRAMPercentage is below the 65 default to reserve native headroom inside the container limit.
# Tuned against common.container.memory in the servicelinker-deployment-config helm chart -- keep the two in sync.
# Idle pods held 0.7-1 GiB of native memory above heap + metaspace + code cache, so heap growth in the
# nightly burst crossed the limit (exit 137). Suspected cause: glibc keeps freed malloc memory in
# per-thread arenas. MALLOC_ARENA_MAX caps the arenas, and TrimNativeHeapInterval returns freed memory
# to the OS every 5 s. NativeMemoryTracking=summary allows `jcmd 1 VM.native_memory summary` on a live pod.
# ExitOnOutOfMemoryError does not apply to "Direct buffer memory" errors: the JDK throws those in Java code.
ENV MALLOC_ARENA_MAX=2
ENTRYPOINT ["java", \
  "-XX:MaxRAMPercentage=58.0", \
  "-XX:MaxDirectMemorySize=768m", \
  "-XX:TrimNativeHeapInterval=5000", \
  "-XX:NativeMemoryTracking=summary", \
  "-XX:+UseG1GC", \
  "-XX:+ExitOnOutOfMemoryError", \
  "--enable-native-access=ALL-UNNAMED", \
  "-jar", "app.jar"]
