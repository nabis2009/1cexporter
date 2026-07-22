FROM eclipse-temurin:25-jre
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
RUN addgroup --system --gid 1001 app && adduser --system --uid 1001 --ingroup app app
RUN mkdir -p /app && chown app:app /app
WORKDIR /app
COPY --chown=app:app app.jar app.jar
COPY --chown=app:app users.json users.json
COPY --chown=app:app testdata /logs/testdata
RUN for db in db-ch db-es db-os db-ls db-loki db-alloy db-vl; do \
      mkdir -p /logs/$db && ln -s /logs/testdata /logs/$db/1Cv8Log; \
    done && chown -R app:app /logs
ENV ONEC_LOG_SECURITY_USERS_FILE=/app/users.json
USER app
ENTRYPOINT ["java", "-jar", "app.jar"]
