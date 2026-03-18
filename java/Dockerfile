FROM eclipse-temurin:21-jdk-alpine AS builder

WORKDIR /build

# Download MySQL JDBC driver
RUN wget -q "https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/8.3.0/mysql-connector-j-8.3.0.jar" -O mysql-connector.jar
RUN wget -q "https://repo1.maven.org/maven2/com/fasterxml/woodstox/woodstox-core/6.7.0/woodstox-core-6.7.0.jar" -O woodstox-core.jar
RUN wget -q "https://repo1.maven.org/maven2/org/codehaus/woodstox/stax2-api/4.2.2/stax2-api-4.2.2.jar" -O stax2-api.jar

COPY src/ ./src/

RUN mkdir -p /app/lib
RUN javac -cp "mysql-connector.jar:woodstox-core.jar:stax2-api.jar" -d /app src/*.java
RUN cp mysql-connector.jar /app/lib/mysql-connector.jar
RUN cp woodstox-core.jar /app/lib/woodstox-core.jar
RUN cp stax2-api.jar /app/lib/stax2-api.jar

FROM eclipse-temurin:21-jre-alpine

COPY --from=builder /app /app

WORKDIR /app
