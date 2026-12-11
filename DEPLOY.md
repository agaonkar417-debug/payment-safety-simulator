# Deploy to the web (Render, free)

You get a public link like `https://payment-safety-simulator.onrender.com` that anyone can open.

## 1. Put the code on GitHub
The repo `payment-safety-simulator` (private is fine) must contain these files at the top level:
`PaymentServer.java`, `client.html`, `Dockerfile`, `render.yaml`.

## 2. Create the service on Render
1. Sign up at https://render.com with **Sign in with GitHub**, and allow Render to see the repo.
2. Click **New → Blueprint**, pick `payment-safety-simulator`, and click **Apply**.
   (Or **New → Web Service**, pick the repo, Language **Docker**, Instance type **Free**.)
3. When it asks for `TWILIO_ACCOUNT_SID`, `TWILIO_AUTH_TOKEN` and `TWILIO_VERIFY_SERVICE_SID`, paste your values.
   Leave them empty if you only want simulated SMS.
4. Wait for the build (2–4 minutes). The log ends with `Smart Payment Safety Simulator running on ...`
   and `Real SMS: ON (Twilio Verify)`. Open the `.onrender.com` link at the top of the page.

## Good to know
- Free services go to sleep after 15 minutes without visitors. The first visit after that takes about a minute to wake up.
  Open the link a minute before you demo.
- Real SMS on a Twilio trial only reaches numbers verified in your Twilio account (up to 5). Anyone else still gets the simulated OTP on the on-screen phone.
- Anti-spam limits stay on: 5 real SMS per number per hour, 30 per hour in total.
- Your Twilio keys live only in Render's Environment settings, never in the code.
- Every push to GitHub redeploys automatically.
