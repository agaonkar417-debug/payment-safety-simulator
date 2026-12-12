# Smart Payment Safety Simulator

A student project that shows how an online checkout stays safe when services fail.
It runs on Claude, with no server to host:
**https://claude.ai/artifact/HuBP2khdKM1Eg25VatFGt8**

Simulation only: no real payment, SMS or money transfer happens.

## What it shows

- **Client to service:** a browser client calls Order, Payment and Delivery services through an API (simulated network with 5G, 4G or 3G speeds).
- **OTP after the order is placed:** a 6-digit code, valid for 60 s, with 3 attempts and 3 resends. Payment starts only after the right code is entered.
- **OTP delivery that needs network:** SMS needs mobile signal; app notification and email need Wi-Fi or mobile data. Messages wait until the phone is reachable, and "auto" falls back from SMS to app and email after 8 s. A troubleshooting checklist shows where each message is.
- **Retry:** when Payment is busy, the client retries up to 3 times, 1 s apart.
- **Slow network timeout:** after 3 s the client stops waiting and checks the payment status instead of paying twice.
- **Circuit breaker:** opens after 3 failures in a row, blocks calls for 6 s, then lets one half-open test call through.
- **Monitoring dashboard** and live network and service logs.

## Get the OTP on your real phone

1. Open the link on your computer.
2. Open the same link on your phone, signed in to the same Claude account, and tap **use as my phone**.
3. Place an order on the computer. The OTP appears on the phone, and the computer shows when the phone received it.

The OTP travels through your private Claude storage, so it arrives only while the phone has internet. Only the page owner can use this; other visitors get the simulated phone.

## Real SMS version (Java server + Twilio)

`server/` holds a Java version where the client calls a real `PaymentServer` over HTTP, and the OTP can
arrive as a **real SMS** through Twilio Verify.

- **On your PC:** run `server/run-with-twilio.bat` (Windows) or `server/run-with-twilio.sh` and paste your
  Twilio values when asked. See `server/TWILIO-SETUP.md`.
- **On the web:** deploy on Railway with the `Dockerfile`; see `DEPLOY-RAILWAY.md`.

Twilio keys are never stored in this repo. They live only in the script window or in the host's settings.

## Real payments
The Java server can take real UPI and card payments through PhonePe (customers can pay with PhonePe, Google Pay or any UPI app). Steps, requirements and safety rules: [server/GO-LIVE.md](server/GO-LIVE.md).

## Files

- `index.html`: the whole app (client and simulated services). Opened outside Claude it still works, with the simulated phone only.
- `server/`: Java `PaymentServer`, its web client `client.html`, run scripts and Twilio setup.
- `Dockerfile`, `DEPLOY-RAILWAY.md`: web hosting for the real-SMS version.
