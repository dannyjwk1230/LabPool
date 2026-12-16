FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre
RUN useradd --system --home-dir /opt/labpool --shell /usr/sbin/nologin labpool
WORKDIR /opt/labpool
COPY --from=build --chown=labpool:labpool /build/target/labpool-0.1.0.jar app.jar
USER labpool
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/opt/labpool/app.jar"]
