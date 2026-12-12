# Get the OTP as a real SMS on your phone (Twilio, free trial)

The web page on claude.ai can only simulate SMS. To get a real text, you run this Java server
with a free Twilio account. It uses **Twilio Verify**, because a Twilio free trial does not allow
custom SMS text, but it does include 40 free verifications.

## 1. Create the Twilio account (about 5 minutes)
1. Sign up at https://www.twilio.com/try-twilio. No card is needed.
2. Sign up with **your own Indian mobile number**. That number is verified automatically,
   and it is the one that will receive the OTP. (On a trial, SMS only goes to the country you signed up from.)
3. In the Console home page, under **Account Info**, copy the **Account SID** (starts with `AC`) and the **Auth Token**.

## 2. Create a Verify service
1. In the Console, open **Verify → Services** and click **Create new**.
2. Name it `ShopDemo`, keep **SMS** on, and save.
3. Copy the **Service SID** (starts with `VA`).

## 3. Run the server on your PC
- **Windows:** double-click `run-with-twilio.bat` and paste the three values when asked
  (the Auth Token is hidden while you type). Your browser opens http://localhost:8090
  (or the next free port; another program may already use 8080).
- **Mac/Linux:** run `./run-with-twilio.sh`.
- You need Java JDK 17 or newer (`javac -version` to check).

## 4. Try it
1. Type your mobile number (the one you signed up with), keep "SMS first…" or pick "SMS only", and press **Place order**.
2. A real SMS from Twilio with a 6-digit code arrives on your phone. Type that code and press **Verify and pay**.
   The code shown on the on-screen phone also still works.

## If the SMS doesn't arrive
Look at the **Service log** panel on the page. Every real SMS shows "sent" or "failed" with Twilio's own reason.
- **"number is unverified" / trial error:** a trial can only text verified numbers (up to 5).
  Add others in the Console under **Phone Numbers → Manage → Verified Caller IDs**.
- **Error 20003:** the Account SID or Auth Token is wrong. Run the script again.
- **"skipped: limit … reached":** the server's anti-spam limit (5 SMS per number per hour). Wait, or restart the server.
- Server window says **Real SMS: off**: one of the three values was empty.
- Trial limits: 30 days, 40 verifications, 100 SMS.

Your keys only live in that server window while it runs. Never put them in the code or on GitHub.

## Put it on the web
See **DEPLOY-RAILWAY.md** in the main folder. Your keys go into Railway's Variables, never into GitHub.
