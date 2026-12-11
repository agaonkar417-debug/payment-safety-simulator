# Claude-hosted version

`index.html` is the version of the simulator that runs as a Claude artifact:
https://claude.ai/artifact/HuBP2khdKM1Eg25VatFGt8

- The client and the services (Order, Payment, Delivery, circuit breaker, OTP) run in the browser over a simulated network.
- **Real phone through Claude:** open the same link on your phone (signed in to the same Claude account) and tap **use as my phone**. OTPs are stored in your private Claude storage and appear on the phone while it has internet; the phone sends back a "received" receipt. Only the page owner can do this.
- It needs Claude's `db` and `user` capabilities, so opened as a plain file it falls back to the simulated phone only.

For a real Java backend with optional Twilio SMS, use `PaymentServer.java` in the repo root (see `DEPLOY.md`).
