# Smart Payment Safety Simulator — client/service version

Client (`client.html`, runs in the browser) → Java `PaymentServer` (Order, Payment, Delivery services).
Simulation only: no real payments. OTP messages (SMS, app notification, email) are shown on the demo phone on the page via `GET /api/demo/sms`.

## Run locally (JDK 17+)
    javac PaymentServer.java
    java PaymentServer
Open http://localhost:8080 (keep `client.html` in the same folder).

## API
| Method | Path | What it does |
|---|---|---|
| POST | /api/orders | Place order, sends OTP (201). Body `{"phone":"+919876543210","notify":"auto"\|"sms"\|"push"\|"email"\|"all"}`. Phone is required when SMS is used (400 INVALID_PHONE otherwise) |
| POST | /api/orders/{id}/otp | Verify OTP `{"otp":"123456"}` (200 / 401 wrong / 410 expired / 423 locked) |
| POST | /api/orders/{id}/otp/resend | New OTP (max 3) |
| POST | /api/orders/{id}/pay | Charge through the circuit breaker (200 / 503 busy, down or circuit open). With PhonePe keys: returns `{"status":"REDIRECT","redirectUrl":...}`, reuses a pending payment page, 409 PAYMENT_PENDING if one is still being confirmed |
| POST | /api/orders/{id}/refund | Refund a paid order through PhonePe (needs `X-Admin-Token`) |
| GET | /api/config | Payment mode (simulation / sandbox / production), price, product, whether admin is locked |
| POST | /api/phonepe/webhook | PhonePe webhook (checked with SHA256 of username:password, then confirmed with the Order Status API) |
| GET | /api/orders/{id} | Order status (use after a timeout, never pay twice) |
| POST | /api/orders/{id}/cancel | Cancel |
| GET | /api/dashboard | Monitoring numbers |
| POST | /api/admin/payment | `{"state":"busy"\|"crash"\|"healthy"}` |
| GET | /api/orders/{id}/otp/status | Delivery check per channel: DELIVERED / SENDING / WAITING_FOR_PHONE / STANDBY |
| POST | /api/admin/phone | Phone network `{"signal":"good"\|"weak"\|"none"}` |
| POST | /api/admin/wifi | Phone Wi-Fi `{"wifi":"on"\|"off"}` |

## Real payments (PhonePe, Google Pay through UPI)
See [GO-LIVE.md](GO-LIVE.md): sandbox first, then live with production keys.

## Deploy to the web
The server reads `PORT` and listens on 0.0.0.0, so it runs on any Java host. The `Dockerfile` in the
main folder builds it; see **DEPLOY-RAILWAY.md** for step-by-step Railway hosting.

## OTP channels
- **auto** (default): SMS first. If it isn't delivered in 8 s, the same OTP also goes to the app and email.
- SMS needs mobile signal. App notification and email need internet (Wi-Fi or mobile data). Undelivered messages wait in the gateway and arrive when the phone is reachable.

## Real notifications (optional)
- **Browser notification:** tick "Also show a real notification on this device" on the page. Works when the site is opened over https (any host) or on localhost.
- **Real SMS via Twilio:** see **TWILIO-SETUP.md**, or just run `run-with-twilio.bat` (Windows) / `run-with-twilio.sh`.
  - Free trial: set `TWILIO_ACCOUNT_SID`, `TWILIO_AUTH_TOKEN` and `TWILIO_VERIFY_SERVICE_SID`. Twilio Verify texts its own 6-digit code to the number typed at checkout, and the server checks it with Twilio. (Trials don't allow custom SMS text.)
  - Upgraded account: you can instead set `TWILIO_FROM` (your Twilio number) without the Verify SID, and the server sends its own OTP text.
  - Safety limits so a public site can't be used to spam numbers or run up your bill: at most 5 real SMS per number per hour and 30 per hour in total. Set `OTP_SMS_ALLOW` (comma-separated, e.g. `+919876543210`) to send real SMS only to those numbers.
- **Real app message via Telegram (free):** create a bot with @BotFather, send it any message, then set `TELEGRAM_BOT_TOKEN` and `TELEGRAM_CHAT_ID`. App-notification OTPs are then also sent to that Telegram chat.
- When none are set, nothing real is sent. The server prints which ones are ON when it starts, and the service log shows "sent" or "failed" for each real message.
