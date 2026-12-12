# Deploy the real-SMS version on Railway

You get a fixed public link like `https://payment-safety-simulator-production.up.railway.app`
that works while your PC is off. Railway builds the `Dockerfile` in this repo, which runs the Java
server in `server/`.

## 1. Create the Railway project (about 5 minutes)
1. Open https://railway.com and log in with **GitHub**. No card is needed.
2. If Railway shows **Limited Trial**, verify your account at https://railway.com/verify.
   A limited account has restricted outbound network access, and the server must reach Twilio to send the SMS.
3. Click **New Project → Deploy from GitHub repo** and pick `payment-safety-simulator`.
   Allow Railway to see the repo if it asks. Railway finds the `Dockerfile` and starts building.

## 2. Add your Twilio values (only here, never in GitHub)
Open the service, go to **Variables**, and add:

| Name | Value |
|---|---|
| `TWILIO_ACCOUNT_SID` | starts with `AC` |
| `TWILIO_AUTH_TOKEN` | your Auth Token |
| `TWILIO_VERIFY_SERVICE_SID` | starts with `VA` |
| `OTP_SMS_ALLOW` | your mobile number, e.g. `+919876543210` (comma-separated for more) |
| `PORT` | `8080` |

`OTP_SMS_ALLOW` makes sure strangers who open your public link can't use your Twilio credit.
Other numbers still get the simulated OTP on the on-screen phone. Railway redeploys after you save.

## 3. Get the public link
1. In the service, open **Settings → Networking** and click **Generate Domain**. If it asks for a port, enter `8080`.
2. Open the `.up.railway.app` link.
3. The **Deploy Logs** should show `Real SMS: ON (Twilio Verify)`. If it says `off`, a variable is missing.

## Good to know
- Railway's trial gives $5 for 30 days; after that the Free plan gives $5 a month. This small server uses very little of it.
- On the Free plan the service sleeps after a few minutes without visitors and wakes on the next visit,
  so the first page load can take a little longer. Open the link a minute before you demo.
- A Twilio trial only texts verified numbers (up to 5), and has 40 free verifications.
- Every push to `main` redeploys automatically.
- The Claude-hosted version (`index.html`) is separate and keeps working without any of this.

## Real payments

To take real PhonePe / Google Pay (UPI) payments on this deploy, follow [server/GO-LIVE.md](server/GO-LIVE.md). Add a Railway Volume at `/data` and set `PAYMENTS_FILE=/data/payments.json` so payment records survive redeploys.
