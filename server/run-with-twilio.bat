@echo off
rem Smart Payment Safety Simulator - run with REAL OTP SMS through Twilio Verify.
rem Your keys are only kept in this window while it runs. They are not saved anywhere.
cd /d "%~dp0"
title Payment Simulator (real SMS)
echo.
echo  Smart Payment Safety Simulator - real OTP SMS with Twilio Verify
echo  Find these in the Twilio Console (see TWILIO-SETUP.md).
echo.
set /p TWILIO_ACCOUNT_SID=  Account SID (starts with AC): 
for /f "usebackq delims=" %%t in (`powershell -NoProfile -Command "$s=Read-Host '  Auth Token (hidden)' -AsSecureString; [Runtime.InteropServices.Marshal]::PtrToStringAuto([Runtime.InteropServices.Marshal]::SecureStringToBSTR($s))"`) do set "TWILIO_AUTH_TOKEN=%%t"
set /p TWILIO_VERIFY_SERVICE_SID=  Verify Service SID (starts with VA): 
echo.
where javac >nul 2>nul || (echo  Java JDK not found. Install JDK 17 or newer, then run this again. & pause & exit /b 1)
javac PaymentServer.java || (echo  Compile failed. & pause & exit /b 1)
rem Use the first free port from 8090 (another program may already use 8080).
set PORT=8090
:findport
netstat -ano | findstr /r /c:":%PORT% .*LISTENING" >nul && (set /a PORT+=1 & goto findport)
echo  Opening http://localhost:%PORT% in your browser in a few seconds...
start "" /min cmd /c "timeout /t 3 /nobreak >nul & start http://localhost:%PORT%"
java PaymentServer
pause
