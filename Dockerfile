FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
# .mvn/jvm.config holds the jdk.compiler flags Error Prone needs; without it javac fails.
COPY .mvn ./.mvn
RUN mvn dependency:go-offline -q
# The MockPay OpenAPI spec: openapi-generator-maven-plugin generates the payment client from it.
COPY api-specs ./api-specs
COPY src ./src
RUN mvn package -DskipTests -q

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /build/target/event-manager-1.0.0.jar app.jar
EXPOSE 8080 9091
ENTRYPOINT ["java", "-jar", "app.jar"]
