ARG APP_SOURCE=build
FROM maven:3.9.12-eclipse-temurin-17 AS build
WORKDIR /build
COPY . /build/
ARG MODULE=online
RUN mvn -B -f /build/pom.xml -pl "$MODULE" -am -DskipTests package \
    && mkdir /artifact && cp /build/"$MODULE"/target/asap-*.jar /artifact/app.jar

FROM scratch AS packaged
ARG MODULE
COPY apps/${MODULE}.jar /artifact/app.jar

FROM ${APP_SOURCE} AS selected
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=selected /artifact/app.jar /app/app.jar
RUN mkdir -p /var/lib/asap && chown 10001:10001 /var/lib/asap
ENV ASAP_BIND=0.0.0.0 ASAP_PORT=8080 ASAP_DATA_DIR=/var/lib/asap JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=65.0
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java","-jar","/app/app.jar"]
