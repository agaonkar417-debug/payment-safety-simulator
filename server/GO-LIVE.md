# Taking real payments with PhonePe (Google Pay works too)

With PhonePe keys set, the Payment Service stops simulating and sends the customer to PhonePe's secure payment page. There the customer can pay with PhonePe, Google Pay or any other UPI app, or with a card. The server then confirms every payment with PhonePe, keeps checking ones that are still pending, and refunds automatically when something goes wrong.

The same code runs in two modes:

| Mode | How | Money |
|---|---|---|
| Sandbox | PhonePe keys set, `PHONEPE_ENV` not set | Test money only |
| Live | Production keys and `PHONEPE_ENV=production` | **Real money** |

PhonePe gives out production keys only after it approves your sandbox test, so everyone starts in sandbox.

## 0. What PhonePe will ask for

- **Something real to sell.** Gateways approve real products or services with real prices. A shop that says "demo product" will be rejected.
- **KYC documents.** These are PAN, ID and address proof, a bank account in your name or your business's name, and proof of business (for example an Udyam registration, a shop licence or GST).
- **GST.** PhonePe's own guide says it needs a GSTIN for website checkout. If you have no GST, Razorpay, Cashfree and PayU accept a GST declaration instead. This server is written for PhonePe, so switching gateways needs a code change.
- **A public https website with policy pages.** The Railway deploy gives you the https address. This server already serves `/terms`, `/refund-policy`, `/privacy` and `/contact`. They fill in your details from the variables below, so you don't edit any HTML.

## 1. Get sandbox keys

1. Sign up on the PhonePe Business Dashboard (business.phonepe.com). Choose Payment Gateway and online payments.
2. Get the sandbox **Client ID**, **Client Secret** and **Client Version**. They are in the dashboard's developer or test section, or PhonePe's integration team sends them.
3. Never paste these keys into a chat, into the code or into GitHub. They go only into your host's Variables.

## 2. Run the sandbox test

In Railway, open your service, then Variables, and add:

| Variable | Value |
|---|---|
| `PHONEPE_CLIENT_ID` | from PhonePe |
| `PHONEPE_CLIENT_SECRET` | from PhonePe |
| `PHONEPE_CLIENT_VERSION` | from PhonePe (default `1`) |
| `PUBLIC_URL` | your site, for example `https://your-app.up.railway.app` |
| `ADMIN_TOKEN` | a long random password that only you know (protects refunds and admin controls) |
| `PAYMENTS_FILE` | `/data/payments.json`, then add a Railway **Volume** mounted at `/data` so payment records survive redeploys |
| `PRODUCT_NAME`, `PRODUCT_PRICE_RUPEES` | what you sell and its price |
| `MERCHANT_NAME`, `MERCHANT_EMAIL`, `MERCHANT_PHONE`, `MERCHANT_ADDRESS`, `CITY`, `POLICY_UPDATED` | shown on the policy pages |

Then test with PhonePe's Test App (Android package `com.phonepe.simulator`). It lets you pick a Success, Failure or Pending result. PhonePe's sandbox page lists test cards. Try each of these:

- [ ] A successful payment shows "Payment received" and the order is paid
- [ ] A failed payment shows "The payment failed" and Try again starts a new payment
- [ ] A pending payment: close the PhonePe page and come back. The page keeps checking, and Continue payment reopens the same page without starting a second payment
- [ ] Cancel the order while the payment is pending, then complete it. The server refunds it by itself
- [ ] A refund from the admin call below completes
- [ ] Restart the service. Paid orders are still there

Send PhonePe your test results to get UAT sign-off.

## 3. Webhook (recommended)

In the PhonePe dashboard, set the webhook URL to `https://YOUR-SITE/api/phonepe/webhook`, with a username and password you choose. Put the same two values in `PHONEPE_WEBHOOK_USER` and `PHONEPE_WEBHOOK_PASS`. The server checks the `Authorization` header, which must be SHA256 of `username:password`. Even then it confirms every event with PhonePe's Order Status API before it changes anything, so a fake webhook cannot mark an order as paid. Without a webhook, the background checks still catch every payment, just a little later.

## 4. Go live

1. After KYC approval and UAT sign-off, PhonePe gives you production keys. Replace the three `PHONEPE_` variables with them and add `PHONEPE_ENV=production`.
2. Set `PRODUCT_PRICE_RUPEES=1` and pay ₹1 yourself. Then refund it with the admin call below and check that it reaches your account.
3. Set the real price.

What changes in live mode:

- OTPs are never shown on the page.
- If real SMS is not set up, the OTP step is skipped. The customer's UPI PIN or card OTP at PhonePe protects the payment instead.
- Admin controls, the service log and refunds need `ADMIN_TOKEN`. The "break the payment service" demo controls and the simulated phone are hidden.
- Live payments refuse to start until `PUBLIC_URL` is set.

## Refund an order (admin)

```
curl -X POST https://YOUR-SITE/api/orders/ORD-1001/refund -H "X-Admin-Token: YOUR_ADMIN_TOKEN"
```

In Windows PowerShell:

```
Invoke-RestMethod -Method Post -Uri https://YOUR-SITE/api/orders/ORD-1001/refund -Headers @{"X-Admin-Token"="YOUR_ADMIN_TOKEN"}
```

## How the server keeps money safe

These match the failures in the simulator's UPI lab.

| What goes wrong | What the server does |
|---|---|
| The customer pays but never comes back to the site (result lost, F22/F23) | A background check asks PhonePe after 3 s, 6 s, 10 s and so on, up to every 5 minutes, for 48 hours |
| PhonePe's webhook never arrives (F25) | The same background check finds the payment |
| The customer presses Pay twice | While a payment is pending, Pay reopens the same PhonePe page. A second payment is never created |
| A payment completes after the order was cancelled or already paid | Refunded automatically |
| A refund request times out (F28) | Retried with the same refund ID after checking its status first, so it can never refund twice |
| PhonePe is down or returns errors (F2, F12) | The circuit breaker opens after 3 failures in a row and pauses payments for 6 s. No money is taken |
| The payment fails after money left the account (F13 to F21) | PhonePe and the bank reverse it automatically, and the customer is told (RBI limit for shop payments: T+5) |
| The server restarts | Payment records reload from `PAYMENTS_FILE` and pending checks resume |
| Someone changes the price in the browser | The server sets the price. The browser never sends it |

## All variables

| Variable | Needed | Meaning |
|---|---|---|
| `PHONEPE_CLIENT_ID`, `PHONEPE_CLIENT_SECRET` | yes | Turns real payments on |
| `PHONEPE_CLIENT_VERSION` | from PhonePe | Default `1` |
| `PHONEPE_ENV` | live only | `production` means real money; anything else means sandbox |
| `PUBLIC_URL` | live | Your https address. PhonePe sends customers back here |
| `ADMIN_TOKEN` | live | Protects refunds, admin controls and the service log |
| `PHONEPE_WEBHOOK_USER`, `PHONEPE_WEBHOOK_PASS` | recommended | Same values as in the PhonePe dashboard |
| `PAYMENTS_FILE` | recommended | Where payment records are saved (default `payments.json`) |
| `PRODUCT_NAME`, `PRODUCT_PRICE_RUPEES` | yes | What you sell and its price (default Rs 1499) |
| `MERCHANT_NAME`, `MERCHANT_EMAIL`, `MERCHANT_PHONE`, `MERCHANT_ADDRESS`, `CITY`, `POLICY_UPDATED` | for KYC | Shown on the policy pages |
| `PHONEPE_MERCHANT_ID` | partners only | Sent as `X-MERCHANT-ID` |
| `PHONEPE_BASE_URL` | testing only | Points the server at a fake PhonePe |

The PhonePe API calls follow PhonePe's Standard Checkout v2 documentation as of December 2026. They were tested against a fake PhonePe server, not yet against PhonePe's real sandbox, because that needs your keys.
