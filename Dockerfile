# Real-SMS version of the simulator (Java server in server/). Railway and similar hosts build this automatically.
FROM eclipse-temurin:21-jdk
WORKDIR /app
COPY server/PaymentServer.java server/client.html ./
RUN javac PaymentServer.java
EXPOSE 8080
CMD ["java", "PaymentServer"]
