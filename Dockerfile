FROM eclipse-temurin:25-jre-jammy

# go + git + ssh: private Go modules (go-private)
ARG GO_VERSION=1.24.7
RUN apt-get update \
    && apt-get install -y --no-install-recommends git openssh-client ca-certificates curl \
    && curl -fsSL https://go.dev/dl/go${GO_VERSION}.linux-$(dpkg --print-architecture).tar.gz | tar -C /usr/local -xz \
    && rm -rf /var/lib/apt/lists/*
ENV PATH=/usr/local/go/bin:$PATH

WORKDIR /app

ARG JAR_FILE=server/target/kkrepo-server-1.5.2.jar

RUN groupadd --system kkrepo \
    && useradd --system --gid kkrepo --home-dir /app --shell /usr/sbin/nologin kkrepo

COPY ${JAR_FILE} /app/kkrepo.jar

ENV JAVA_OPTS="" \
    SPRING_PROFILES_ACTIVE=default

EXPOSE 8080 8081

USER kkrepo

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/kkrepo.jar \"$@\"", "--"]
