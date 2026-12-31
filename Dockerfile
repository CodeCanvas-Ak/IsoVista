FROM maven:3.9.11-eclipse-temurin-25 AS build_jar
WORKDIR /jar
ARG ISOVISTA_COMMIT=unknown
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -Dmaven.test.skip=true "-Disovista.commit=${ISOVISTA_COMMIT}" package

FROM eclipse-temurin:25-jdk-jammy AS temurin_jdk

FROM node:24.15.0-bookworm-slim AS build_frontend
WORKDIR /web
COPY frontend/package*.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY frontend .
RUN npm run build

FROM ubuntu:22.04 AS runtime_dependencies
# Keep full Temurin 25 JDK: ycsb_scan_conflict.py runs ScanConflict.java in source-file mode.
ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/java/openjdk/bin:${PATH}
WORKDIR /app

# A mirror can briefly serve package indexes from different syncs.
# Local builds (dev.py l3) pass --build-arg APT_MIRROR=mirrors.ustc.edu.cn to avoid official apt throttling;
# default APT_MIRROR is empty so CI/published builds use official sources unchanged.
ARG APT_MIRROR=
RUN if [ -n "$APT_MIRROR" ]; then \
        sed -i "s|http://archive.ubuntu.com|http://${APT_MIRROR}|g; s|http://security.ubuntu.com|http://${APT_MIRROR}|g" /etc/apt/sources.list \
        && echo 'Acquire::ForceIPv4 "true";' > /etc/apt/apt.conf.d/99force-ipv4; \
    fi; \
    attempt=1; \
    until apt-get -o APT::Update::Error-Mode=any update; do \
        if [ "$attempt" -eq 3 ]; then exit 1; fi; \
        sleep "$((attempt * 5))"; \
        attempt=$((attempt + 1)); \
    done; \
    apt-get install -y --no-install-recommends \
    ca-certificates cmake g++ graphviz libboost-log-dev libgmp-dev make \
    procps python3 python3-pip zlib1g-dev \
    && rm -rf /var/lib/apt/lists/*

COPY --from=temurin_jdk /opt/java/openjdk /opt/java/openjdk
RUN printf '%s\n' '/opt/java/openjdk/lib/server' > /etc/ld.so.conf.d/temurin-25.conf && ldconfig

COPY src/main/resources/lib* /lib/x86_64-linux-gnu/
RUN ln -s /lib/x86_64-linux-gnu/libmonosat.so /lib/x86_64-linux-gnu/liblibmonosat.so

COPY third_party ./third_party
# Java checkers use the bundled JNI library. Build the Python binding used by Viper.
RUN cmake -S third_party/monosat -B /tmp/monosat-build -DPYTHON=ON -DBUILD_STATIC=OFF -DSHOW_GIT_VERSION=OFF \
    && cmake --build /tmp/monosat-build --parallel "$(nproc)" \
    && cmake --install /tmp/monosat-build \
    && rm -rf /tmp/monosat-build

COPY backend/requirements.txt /tmp/backend-requirements.txt
RUN pip install --no-cache-dir -r third_party/Viper/src/docker/requirements.txt -r /tmp/backend-requirements.txt

FROM runtime_dependencies
ARG ISOVISTA_COMMIT=unknown
# Temurin's default java.library.path omits Debian/Ubuntu multiarch dirs holding libmonosat.
ENV ISOVISTA_COMMIT=${ISOVISTA_COMMIT} \
    LD_LIBRARY_PATH=/lib/x86_64-linux-gnu

COPY --from=build_jar /jar/target/DBTest-1.0-SNAPSHOT-shaded.jar ./
COPY --from=build_frontend /web/dist ./dist
COPY src/main/resources/isovista-checkers.json ./
COPY backend ./backend
COPY examples/histories ./examples/histories
COPY benchmarks/regression ./benchmarks/regression
COPY run.sh .
RUN chmod +x run.sh
EXPOSE 8080 8000
CMD ["./run.sh"]
