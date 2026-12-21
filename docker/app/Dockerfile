FROM eclipse-temurin:21.0.11_10-jre-noble AS runtime
WORKDIR /opt/kiravideo
ENTRYPOINT ["java", "-jar", "/opt/kiravideo/app.jar"]

FROM runtime AS api
RUN apt-get -o Acquire::Retries=3 update && apt-get -o Acquire::Retries=3 install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
COPY target/kiravideo-0.1.0-SNAPSHOT.jar app.jar
USER 10001

FROM runtime AS worker
RUN apt-get -o Acquire::Retries=3 update && apt-get -o Acquire::Retries=3 install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/*
COPY target/kiravideo-0.1.0-SNAPSHOT.jar app.jar
ENV SPRING_PROFILES_ACTIVE=worker
USER 10001
