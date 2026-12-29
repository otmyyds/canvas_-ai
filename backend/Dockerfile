# 完整 AI 版后端镜像：源码构建后运行 Spring Boot 可执行 jar
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
ENV SERVER_PORT=6002
COPY --from=build /build/target/doc-canvas-*.jar /app/app.jar
EXPOSE 6002
ENTRYPOINT ["java", "-Dfile.encoding=UTF-8", "-jar", "/app/app.jar"]
