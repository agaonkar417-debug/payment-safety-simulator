FROM eclipse-temurin:21-jdk
WORKDIR /app
COPY PaymentServer.java client.html ./
RUN javac PaymentServer.java
ENV PORT=8080
EXPOSE 8080
CMD ["java", "PaymentServer"]
