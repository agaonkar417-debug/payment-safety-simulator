#!/usr/bin/env bash
# Smart Payment Safety Simulator - run with REAL OTP SMS through Twilio Verify.
# Your keys are only kept in this terminal session. They are not saved anywhere.
cd "$(dirname "$0")" || exit 1
echo "Smart Payment Safety Simulator - real OTP SMS with Twilio Verify (see TWILIO-SETUP.md)"
read -rp "  Account SID (starts with AC): " TWILIO_ACCOUNT_SID
read -rsp "  Auth Token (hidden): " TWILIO_AUTH_TOKEN; echo
read -rp "  Verify Service SID (starts with VA): " TWILIO_VERIFY_SERVICE_SID
export TWILIO_ACCOUNT_SID TWILIO_AUTH_TOKEN TWILIO_VERIFY_SERVICE_SID
command -v javac >/dev/null || { echo "Java JDK not found. Install JDK 17 or newer."; exit 1; }
javac PaymentServer.java || exit 1
echo "Open http://localhost:8080 in your browser"
java PaymentServer
