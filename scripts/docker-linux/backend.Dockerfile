FROM eclipse-temurin:21-jre
WORKDIR /app
ENV SERVER_PORT=6002
COPY app.jar /app/app.jar
EXPOSE 6002
ENTRYPOINT ["java", "-Xms256m", "-Xmx1g", "-Dfile.encoding=UTF-8", "-jar", "/app/app.jar"]
