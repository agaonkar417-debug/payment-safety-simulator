# Java server version of the simulator (server/): real SMS and real PhonePe payments when their keys are set. Railway builds this automatically.
FROM eclipse-temurin:21-jdk
WORKDIR /app
COPY server/PaymentServer.java server/*.html ./
RUN javac PaymentServer.java
EXPOSE 8080
CMD ["java", "PaymentServer"]
