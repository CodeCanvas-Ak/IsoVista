ARG ISOVISTA_IMAGE=isovista:local
FROM maven:3.9.11-eclipse-temurin-25 AS maven

FROM ${ISOVISTA_IMAGE}

COPY --from=maven /usr/share/maven /opt/maven

ENV JAVA_HOME=/opt/java/openjdk \
    PATH=/opt/maven/bin:/opt/java/openjdk/bin:${PATH} \
    LD_LIBRARY_PATH=/lib/x86_64-linux-gnu \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8 \
    JAVA_TOOL_OPTIONS="-Djava.library.path=/lib/x86_64-linux-gnu -Dfile.encoding=UTF-8"

WORKDIR /workspace
