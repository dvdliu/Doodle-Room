# Build the jar with Maven, then run it on a slim Java runtime.
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/collaborative-whiteboard-1.0-SNAPSHOT.jar app.jar
# Render sets PORT. The server falls back to 8080 when it is missing.
EXPOSE 8080
CMD ["java", "-cp", "app.jar", "com.doodleroom.DoodleRoomServer"]
