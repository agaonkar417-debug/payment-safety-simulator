import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Smart Payment Safety Simulator - client/service backend.
 *
 * Order Service, Payment Service and Delivery Service with:
 *  - OTP after the order is placed (6 digits, 60 s, 3 attempts, 3 resends)
 *  - OTP by SMS, app notification or email, each delivered only while the phone can be reached
 *    (SMS needs mobile signal, app/email need Wi-Fi or mobile data), with automatic fallback
 *  - optional REAL delivery: SMS via Twilio and app-style messages via a Telegram bot (env vars)
 *  - circuit breaker on Order -> Payment (threshold 3, 6 s cool-down, half-open test)
 *  - busy / crash / restore controls and a monitoring dashboard
 *
 * Payments are simulated unless PhonePe keys are set. With PHONEPE_CLIENT_ID and PHONEPE_CLIENT_SECRET the
 * Payment Service takes real UPI / card payments through the PhonePe Payment Gateway (Standard Checkout v2):
 * sandbox (test money) by default, real money only with PHONEPE_ENV=production. See GO-LIVE.md.
 * Real SMS / Telegram are sent only if you set the env vars listed in README.md.
 *
 * Run locally:  javac PaymentServer.java && java PaymentServer
 * Then open http://localhost:8080  (set PORT to change the port, e.g. on a host)
 */
public class PaymentServer {

    static final int THRESHOLD = 3;
    static final long COOLDOWN_MS = 6000;
    static final long OTP_TTL_MS = 60000;
    static final int MAX_ATTEMPTS = 3;
    static final int MAX_RESENDS = 3;

    static final SecureRandom RANDOM = new SecureRandom();
    static final Object LOCK = new Object();

    // Payment Service state
    static boolean healthy = true;
    static boolean busy = false;
    static boolean busyRecovers = true;
    static int busyHits = 0;

    // Circuit breaker state (inside Order Service)
    static String breaker = "CLOSED";
    static long openedAt = 0;
    static int consecutive = 0;

    // Monitoring counters
    static int failures = 0, recoveries = 0, ordersPlaced = 0, paid = 0, blocked = 0, otpSent = 0, otpFailed = 0;
    static int seq = 1000;

    static final Map<String, Order> ORDERS = new LinkedHashMap<>();
    static final Deque<String> SMS = new ArrayDeque<>();          // delivered messages shown on the demo phone
    static final java.util.List<Msg> OUTBOX = new java.util.ArrayList<>();  // notification queue (all channels)
    static String phoneSignal = "good";                            // good | weak | none
    static boolean phoneWifi = false;
    static int msgDelivered = 0, fallbacks = 0, msgSeq = 0;
    static final long FALLBACK_MS = 8000;
    static final Map<String, String> CHANNEL_NAME = Map.of("sms", "SMS", "push", "App notification", "email", "Email");

    static class Order {
        String id, status = "OTP_PENDING", otp, paymentId, mode = "auto", phone;
        long otpExpires, sentAt;
        int attempts, resends;
        boolean fellBack, realSms;     // realSms: a real Twilio SMS was sent for the current code
        java.util.List<Msg> msgs = new java.util.ArrayList<>();
        // real payments (PhonePe): every try gets its own merchantOrderId, e.g. ORD-1001-1, ORD-1001-2
        long amountPaise = pricePaise(), lastSync;
        String paidBy;
        java.util.List<Attempt> tries = new java.util.ArrayList<>();
        java.util.List<Refund> refunds = new java.util.ArrayList<>();
    }

    static class Attempt {
        String merchantOrderId, pgOrderId, state = "STARTING", redirectUrl, transactionId, paymentMode, errorCode;
        long created = System.currentTimeMillis(), expireAt, nextCheck;
        int checks;
    }

    static class Refund {
        String merchantRefundId, originalMerchantOrderId, refundId, state = "STARTING", reason, errorCode;
        long amount, created = System.currentTimeMillis(), nextCheck;
        int checks;
        boolean fullOrder;            // refund of the payment that paid the order (the order becomes REFUNDED)
    }

    static class Msg {
        int id; String orderId, otp, channel, status, to;  // status: QUEUED | STANDBY | DELIVERED | SUPERSEDED
        long created = System.currentTimeMillis(), since = -1, deliveredAt = 0;
        boolean warned;
    }

    // ---------------------------------------------------------------- helpers

    static String json(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append('"').append(kv[i]).append("\":");
            Object v = kv[i + 1];
            if (v == null) sb.append("null");
            else if (v instanceof Number || v instanceof Boolean) sb.append(v);
            else if (v instanceof String s && s.startsWith("[")) sb.append(s);
            else sb.append(jstr(String.valueOf(v)));
        }
        return sb.append('}').toString();
    }

    static String jstr(String v) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : v.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    static String field(String body, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"?([^\",}]*)\"?").matcher(body == null ? "" : body);
        return m.find() ? m.group(1).trim() : null;
    }

    static void send(HttpExchange ex, int code, String body, String type) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, X-Network");
        ex.sendResponseHeaders(code, data.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(data); }
    }

    static final Deque<String> LOGS = new ArrayDeque<>();

    static void log(String msg) {
        System.out.println("[service] " + msg);
        LOGS.addLast(json("time", System.currentTimeMillis(), "text", msg));
        while (LOGS.size() > 80) LOGS.removeFirst();
    }

    static String paymentState() { return !healthy ? "UNAVAILABLE" : busy ? "BUSY" : "HEALTHY"; }

    static long cooldownLeft() { return Math.max(0, COOLDOWN_MS - (System.currentTimeMillis() - openedAt)); }

    // ---------------------------------------------------------------- service logic

    /** Normalises an Indian mobile number to +91XXXXXXXXXX, or null if it is not valid. */
    static String normPhone(String p) {
        if (p == null) return null;
        String d = p.replaceAll("\\D", "");
        if (d.length() == 12 && d.startsWith("91")) d = d.substring(2);
        else if (d.length() == 11 && d.startsWith("0")) d = d.substring(1);
        return d.matches("[6-9]\\d{9}") ? "+91" + d : null;
    }

    static String maskPhone(String p) {
        return p == null ? "" : "+91 " + p.substring(3, 5) + "xxx xx" + p.substring(10);
    }

    static boolean needsPhone(String mode) { return !mode.equals("push") && !mode.equals("email"); }

    static String mode(String body) {
        String n = field(body, "notify");
        return n != null && (CHANNEL_NAME.containsKey(n) || n.equals("all")) ? n : "auto";
    }

    static void sendOtp(Order o, String mode) {
        o.otp = String.format("%06d", RANDOM.nextInt(1_000_000));
        o.otpExpires = System.currentTimeMillis() + OTP_TTL_MS;
        o.attempts = MAX_ATTEMPTS;
        otpSent++;
        for (Msg old : o.msgs) if (old.status.equals("QUEUED") || old.status.equals("STANDBY")) old.status = "SUPERSEDED";
        o.mode = mode; o.fellBack = false; o.sentAt = System.currentTimeMillis();
        o.msgs = new java.util.ArrayList<>();
        o.realSms = false;
        for (String ch : new String[]{"sms", "push", "email"}) {
            String st = mode.equals("all") || mode.equals(ch) ? "QUEUED"
                : mode.equals("auto") ? (ch.equals("sms") ? "QUEUED" : "STANDBY") : null;
            if (st == null) continue;
            Msg m = new Msg();
            m.id = ++msgSeq; m.orderId = o.id; m.otp = o.otp; m.channel = ch; m.status = st;
            m.to = ch.equals("sms") ? maskPhone(o.phone) : null;
            o.msgs.add(m); OUTBOX.add(m);
            if (st.equals("QUEUED") && RealSender.send(ch, o.id, o.otp, o.phone) && ch.equals("sms")) o.realSms = true;
        }
        String to = maskPhone(o.phone);
        log("Notification Service: OTP for " + o.id + " sending by " + (mode.equals("auto") ? "SMS to " + to + " (app and email on standby)"
            : mode.equals("all") ? "SMS to " + to + ", app and email" : mode.equals("sms") ? "SMS to " + to : CHANNEL_NAME.get(mode)));
        gatewayTick();
    }

    /** How long a channel takes to reach the phone right now, or -1 if it can't. */
    static long reach(String ch) {
        if (ch.equals("sms")) return phoneSignal.equals("none") ? -1 : phoneSignal.equals("weak") ? 5000 : 600;
        long base = ch.equals("email") ? 1500 : 400;
        if (phoneWifi) return base;
        return phoneSignal.equals("good") ? base + 400 : phoneSignal.equals("weak") ? base + 3000 : -1;
    }

    static String why(String ch) {
        return ch.equals("sms") ? "phone has no mobile signal" : "phone has no internet (no Wi-Fi or mobile data)";
    }

    /** Notification gateways: deliver each queued OTP only while the phone can be reached on that channel. */
    static void gatewayTick() {
        long now = System.currentTimeMillis();
        for (Order o : ORDERS.values()) {
            if (!o.mode.equals("auto") || o.fellBack || !o.status.equals("OTP_PENDING") || o.msgs.isEmpty()) continue;
            Msg sms = o.msgs.get(0);
            if (sms.status.equals("QUEUED") && now - o.sentAt >= FALLBACK_MS) {
                o.fellBack = true; fallbacks++;
                for (Msg x : o.msgs) if (x.status.equals("STANDBY")) {
                    x.status = "QUEUED"; x.created = now;
                    RealSender.send(x.channel, o.id, o.otp, o.phone);
                }
                log("Notification Service: SMS for " + o.id + " not delivered after " + FALLBACK_MS / 1000 + " s. Falling back to app notification and email");
            }
        }
        for (Msg m : OUTBOX) {
            if (!m.status.equals("QUEUED")) continue;
            String name = CHANNEL_NAME.get(m.channel);
            long need = reach(m.channel);
            if (need < 0) {
                if (m.since != -1 || !m.warned) log(name + " gateway: " + why(m.channel) + ". OTP for " + m.orderId + " queued until it is reachable");
                m.since = -1; m.warned = true;
                continue;
            }
            if (m.since == -1) {
                m.since = now;
                if (m.warned) log(name + " gateway: phone reachable again, delivering queued OTP for " + m.orderId);
            }
            if (now - m.since >= need) {
                m.status = "DELIVERED"; m.deliveredAt = now; msgDelivered++;
                Order o = ORDERS.get(m.orderId);
                boolean late = o != null && now > o.otpExpires;
                log(name + " gateway: OTP for " + m.orderId + " delivered after " + (now - m.created) / 1000.0 + " s" + (late ? " (code had already expired)" : ""));
                SMS.addFirst(json("id", m.id, "orderId", m.orderId, "otp", m.otp, "channel", m.channel, "to", m.to, "time", now));
                while (SMS.size() > 6) SMS.removeLast();
            }
        }
    }

    /** Optional real delivery. Does nothing unless the env vars are set. */
    static class RealSender {
        static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newHttpClient();

        static String env(String k) { String v = System.getenv(k); return v == null || v.isBlank() ? null : v; }
        static String enc(String s) { return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8); }

        static boolean twilioKeys() { return env("TWILIO_ACCOUNT_SID") != null && env("TWILIO_AUTH_TOKEN") != null; }
        /** Twilio Verify: works on a free trial (Twilio writes and checks the code). */
        static boolean verifyEnabled() { return twilioKeys() && env("TWILIO_VERIFY_SERVICE_SID") != null; }
        /** Plain SMS with our own text: needs an upgraded Twilio account and your own number. */
        static boolean messagesEnabled() { return twilioKeys() && env("TWILIO_FROM") != null; }
        static boolean smsEnabled() { return verifyEnabled() || messagesEnabled(); }
        static String verifyBase() { String b = env("TWILIO_VERIFY_BASE"); return b != null ? b : "https://verify.twilio.com"; }  // override only for testing
        static String twilioAuth() {
            return "Basic " + java.util.Base64.getEncoder().encodeToString((env("TWILIO_ACCOUNT_SID") + ":" + env("TWILIO_AUTH_TOKEN")).getBytes(StandardCharsets.UTF_8));
        }
        static boolean telegramEnabled() { return env("TELEGRAM_BOT_TOKEN") != null && env("TELEGRAM_CHAT_ID") != null; }

        // Abuse limits for real SMS: per number and overall, per hour. Optional allow list.
        static final int MAX_PER_NUMBER_HOUR = 5, MAX_TOTAL_HOUR = 30;
        static final Map<String, java.util.List<Long>> SENT = new java.util.HashMap<>();

        static String smsBlockedReason(String phone) {
            String allow = env("OTP_SMS_ALLOW");
            if (allow != null && !java.util.Arrays.stream(allow.split(",")).map(PaymentServer::normPhone).toList().contains(phone))
                return "number is not in OTP_SMS_ALLOW";
            long hourAgo = System.currentTimeMillis() - 3_600_000;
            SENT.values().forEach(l -> l.removeIf(t -> t < hourAgo));
            if (SENT.getOrDefault(phone, java.util.List.of()).size() >= MAX_PER_NUMBER_HOUR) return "limit of " + MAX_PER_NUMBER_HOUR + " SMS per number per hour reached";
            if (SENT.values().stream().mapToInt(java.util.List::size).sum() >= MAX_TOTAL_HOUR) return "limit of " + MAX_TOTAL_HOUR + " SMS per hour reached";
            return null;
        }

        /** Sends the OTP for real where configured. Returns true if a real message was attempted. */
        static boolean send(String channel, String orderId, String otp, String phone) {
            String text = "ShopDemo (student demo): your OTP for order " + orderId + " is " + otp + ". Valid 60 s. No real payment is made.";
            if (channel.equals("sms") && smsEnabled() && phone != null) {
                String blocked = smsBlockedReason(phone);
                if (blocked != null) { log("Real SMS to " + maskPhone(phone) + " skipped: " + blocked); return false; }
                SENT.computeIfAbsent(phone, k -> new java.util.ArrayList<>()).add(System.currentTimeMillis());
                if (verifyEnabled()) post("Real SMS (Twilio Verify) to " + maskPhone(phone),
                    verifyBase() + "/v2/Services/" + env("TWILIO_VERIFY_SERVICE_SID") + "/Verifications",
                    "To=" + enc(phone) + "&Channel=sms", twilioAuth());
                else post("Real SMS (Twilio) to " + maskPhone(phone),
                    "https://api.twilio.com/2010-04-01/Accounts/" + env("TWILIO_ACCOUNT_SID") + "/Messages.json",
                    "To=" + enc(phone) + "&From=" + enc(env("TWILIO_FROM")) + "&Body=" + enc(text), twilioAuth());
                return true;
            }
            if (channel.equals("push") && telegramEnabled()) {
                post("Real app message (Telegram)", "https://api.telegram.org/bot" + env("TELEGRAM_BOT_TOKEN") + "/sendMessage",
                    "chat_id=" + enc(env("TELEGRAM_CHAT_ID")) + "&text=" + enc(text), null);
                return true;
            }
            return false;
        }

        /** Asks Twilio Verify whether the code the customer typed is the one it texted. */
        static boolean checkVerify(String phone, String code) {
            if (!verifyEnabled() || phone == null || code == null) return false;
            try {
                var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                        verifyBase() + "/v2/Services/" + env("TWILIO_VERIFY_SERVICE_SID") + "/VerificationCheck"))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Authorization", twilioAuth())
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString("To=" + enc(phone) + "&Code=" + enc(code))).build();
                var r = HTTP.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
                boolean ok = r.statusCode() / 100 == 2 && r.body().matches("(?s).*\"status\"\\s*:\\s*\"approved\".*");
                synchronized (LOCK) { log("Twilio Verify check for " + maskPhone(phone) + ": " + (ok ? "approved" : "not approved" + twilioError(r.statusCode(), r.body()))); }
                return ok;
            } catch (Exception e) {
                synchronized (LOCK) { log("Twilio Verify check failed: " + e.getClass().getSimpleName()); }
                return false;
            }
        }

        static String twilioError(int status, String body) {
            if (status / 100 == 2) return "";
            Matcher mm = Pattern.compile("\"message\"\\s*:\\s*\"([^\"]*)\"").matcher(body == null ? "" : body);
            Matcher mc = Pattern.compile("\"code\"\\s*:\\s*(\\d+)").matcher(body == null ? "" : body);
            return " (HTTP " + status + (mc.find() ? ", Twilio error " + mc.group(1) : "") + (mm.find() ? ": " + mm.group(1) : "") + ")";
        }

        static void post(String label, String url, String form, String auth) {
            var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form));
            if (auth != null) req.header("Authorization", auth);
            HTTP.sendAsync(req.build(), java.net.http.HttpResponse.BodyHandlers.ofString()).whenComplete((r, e) -> {
                synchronized (LOCK) {
                    if (e != null) log(label + " failed: " + e.getClass().getSimpleName());
                    else if (r.statusCode() / 100 == 2) log(label + " sent");
                    else log(label + " failed" + twilioError(r.statusCode(), r.body()));
                }
            });
        }
    }

    static void recordFailure(String reason) {
        failures++;
        consecutive++;
        log("Failure: " + reason + " (consecutive " + consecutive + "/" + THRESHOLD + ")");
        if (breaker.equals("HALF-OPEN")) openBreaker("Half-open test failed.");
        else if (consecutive >= THRESHOLD && breaker.equals("CLOSED")) openBreaker("Failure threshold reached.");
    }

    static void openBreaker(String why) {
        breaker = "OPEN";
        openedAt = System.currentTimeMillis();
        log(why + " Circuit breaker OPEN");
    }

    /** Circuit breaker and Payment Service health. Returns null if the call may go ahead. Call while holding LOCK. */
    static Object[] gate() {
            if (breaker.equals("OPEN")) {
                if (cooldownLeft() > 0) {
                    blocked++;
                    log("Circuit breaker OPEN: call to Payment blocked");
                    return new Object[]{503, json("error", "CIRCUIT_OPEN", "retryAfterSec", Math.max(1, (cooldownLeft() + 999) / 1000))};
                }
                breaker = "HALF-OPEN";
                log("Cool-down over. Circuit breaker HALF-OPEN");
            }
            if (!healthy) {
                recordFailure("Payment Service unavailable");
                return new Object[]{503, json("error", "PAYMENT_UNAVAILABLE")};
            }
            if (busy) {
                recordFailure("Payment Service busy");
                busyHits++;
                if (busyRecovers && busyHits >= 2) {
                    busy = false; busyHits = 0; recoveries++;
                    log("Payment Service is responding again");
                }
                return new Object[]{503, json("error", "PAYMENT_BUSY", "retryAfterSec", 1)};
            }
            return null;
    }

    static void gatewayOk() {
        if (breaker.equals("HALF-OPEN")) { breaker = "CLOSED"; recoveries++; log("Half-open test passed. Circuit breaker CLOSED"); }
        consecutive = 0;
    }

    /** Order Service -> Payment Service, through the circuit breaker. Returns {status, body}. Simulated payment. */
    static Object[] charge(Order o, boolean slowNetwork) throws InterruptedException {
        synchronized (LOCK) {
            Object[] g = gate();
            if (g != null) return g;
            o.status = "PROCESSING";
        }
        if (slowNetwork) Thread.sleep(3500);      // slow gateway: the client will time out
        synchronized (LOCK) {
            o.status = "PAID";
            o.paymentId = "PAY-" + Integer.toString(RANDOM.nextInt(Integer.MAX_VALUE), 36).toUpperCase();
            paid++;
            if (breaker.equals("HALF-OPEN")) { breaker = "CLOSED"; recoveries++; log("Half-open test passed. Circuit breaker CLOSED"); }
            consecutive = 0;
            log("Payment Service: " + o.id + " charged (simulated) " + o.paymentId);
            log("Delivery Service: shipment created for " + o.id);
            return new Object[]{200, json("orderId", o.id, "status", "PAID", "paymentId", o.paymentId, "delivery", "CREATED")};
        }
    }


    // ---------------------------------------------------------------- real payments: PhonePe Payment Gateway, Standard Checkout v2
    // Off unless PHONEPE_CLIENT_ID and PHONEPE_CLIENT_SECRET are set. Sandbox (test money) unless PHONEPE_ENV=production.
    // Money safety rules used here:
    //  - the amount always comes from the server (PRODUCT_PRICE_RUPEES), never from the browser
    //  - a pending payment page is reused instead of creating a second payment (no double charge)
    //  - PhonePe's Order Status API is the only source of truth; webhooks only trigger a status check
    //  - a background reconciler keeps checking pending payments and refunds, even if the customer closed the page
    //  - a payment that completes after the order was already paid or cancelled is refunded automatically
    //  - refunds are retried with the same merchantRefundId, so a retry can never refund twice
    //  - payment records are saved to PAYMENTS_FILE, so a restart does not forget a paid order

    static long pricePaise() {
        String p = RealSender.env("PRODUCT_PRICE_RUPEES");
        try { return p == null ? 149900 : Math.max(100, Math.round(Double.parseDouble(p) * 100)); } catch (NumberFormatException e) { return 149900; }
    }
    static String productName() { String n = RealSender.env("PRODUCT_NAME"); return n == null ? "Wireless Headphones" : n; }
    static String rupees(long paise) { return "Rs " + (paise % 100 == 0 ? String.valueOf(paise / 100) : String.format("%.2f", paise / 100.0)); }
    static String sha256Hex(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x));
            return b.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    static boolean same(String a, String b) {
        return a != null && b != null && java.security.MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** Tiny JSON reader for PhonePe's answers (maps, lists, strings, numbers, booleans, null). */
    static class Json {
        final String s; int i;
        Json(String s) { this.s = s; }
        static Object parse(String s) {
            if (s == null || s.isBlank()) return null;
            try { return new Json(s).value(); } catch (RuntimeException e) { return null; }
        }
        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        void expect(char c) { ws(); if (s.charAt(i) != c) throw new IllegalArgumentException("expected " + c); i++; }
        Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                i++; Map<String, Object> m = new LinkedHashMap<>(); ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) { ws(); String k = string(); expect(':'); m.put(k, value()); ws(); if (s.charAt(i) == ',') { i++; continue; } expect('}'); return m; }
            }
            if (c == '[') {
                i++; java.util.List<Object> l = new java.util.ArrayList<>(); ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true) { l.add(value()); ws(); if (s.charAt(i) == ',') { i++; continue; } expect(']'); return l; }
            }
            if (c == '"') return string();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (st == i) throw new IllegalArgumentException("bad json");
            return new java.math.BigDecimal(s.substring(st, i));
        }
        String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n'); case 't' -> b.append('\t'); case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b'); case 'f' -> b.append('\f');
                    case 'u' -> { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                    default -> b.append(e);
                }
            }
        }
        /** get(obj, "payload", "state"); for lists use an index or "last". */
        static Object get(Object o, String... path) {
            for (String p : path) {
                if (o instanceof Map<?, ?> m) o = m.get(p);
                else if (o instanceof java.util.List<?> l) {
                    int k = p.equals("last") ? l.size() - 1 : Integer.parseInt(p);
                    o = k >= 0 && k < l.size() ? l.get(k) : null;
                } else return null;
            }
            return o;
        }
        static String text(Object o, String... path) {
            Object v = get(o, path);
            return v == null ? null : v instanceof java.math.BigDecimal d ? d.toPlainString() : String.valueOf(v);
        }
        static long num(Object o, long dflt, String... path) {
            Object v = get(o, path);
            try { return v instanceof java.math.BigDecimal d ? d.longValue() : v == null ? dflt : Long.parseLong(String.valueOf(v)); } catch (NumberFormatException e) { return dflt; }
        }
    }

    static class PhonePe {
        static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(10)).build();
        static String env(String k) { return RealSender.env(k); }
        static boolean enabled() { return env("PHONEPE_CLIENT_ID") != null && env("PHONEPE_CLIENT_SECRET") != null; }
        static boolean live() { return enabled() && "production".equalsIgnoreCase(env("PHONEPE_ENV")); }
        static String base() {
            String b = env("PHONEPE_BASE_URL");     // only for testing against a fake server
            return b != null ? b : live() ? "https://api.phonepe.com/apis/pg" : "https://api-preprod.phonepe.com/apis/pg-sandbox";
        }
        static String tokenUrl() {
            return env("PHONEPE_BASE_URL") != null || !live() ? base() + "/v1/oauth/token" : "https://api.phonepe.com/apis/identity-manager/v1/oauth/token";
        }
        static String token; static long tokenExpiresAt;

        static class PgException extends Exception {
            final int status; final String code;
            PgException(int status, String code, String msg) { super(msg); this.status = status; this.code = code; }
            String label() { return code != null ? code : status > 0 ? "HTTP " + status : getMessage(); }
        }
        static String why(Exception e) { return e instanceof PgException p ? p.label() : e.getClass().getSimpleName(); }

        static synchronized String token() throws Exception {
            long now = System.currentTimeMillis() / 1000;
            if (token != null && now < tokenExpiresAt - 120) return token;
            String ver = env("PHONEPE_CLIENT_VERSION") != null ? env("PHONEPE_CLIENT_VERSION") : "1";
            String form = "client_id=" + RealSender.enc(env("PHONEPE_CLIENT_ID")) + "&client_version=" + RealSender.enc(ver)
                + "&client_secret=" + RealSender.enc(env("PHONEPE_CLIENT_SECRET")) + "&grant_type=client_credentials";
            var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(tokenUrl())).timeout(java.time.Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form)).build();
            var r = HTTP.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            Object j = Json.parse(r.body());
            if (r.statusCode() / 100 != 2 || Json.text(j, "access_token") == null)
                throw new PgException(r.statusCode(), Json.text(j, "code"), "PhonePe sign-in failed");
            token = Json.text(j, "access_token");
            tokenExpiresAt = Json.num(j, now + 600, "expires_at");
            return token;
        }

        static Object call(String path, String body) throws Exception {
            for (int round = 0; round < 2; round++) {
                var b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base() + path)).timeout(java.time.Duration.ofSeconds(15))
                    .header("Content-Type", "application/json").header("Authorization", "O-Bearer " + token());
                if (env("PHONEPE_MERCHANT_ID") != null) b.header("X-MERCHANT-ID", env("PHONEPE_MERCHANT_ID"));   // partner integrations only
                var r = HTTP.send(body == null ? b.GET().build() : b.POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 401 && round == 0) { synchronized (PhonePe.class) { token = null; } continue; }
                Object j = Json.parse(r.body());
                if (r.statusCode() / 100 != 2) throw new PgException(r.statusCode(), Json.text(j, "code"), Json.text(j, "message"));
                return j;
            }
            throw new PgException(401, "UNAUTHORIZED", "PhonePe rejected the access token");
        }
        static Object create(String merchantOrderId, long paise, String redirectUrl) throws Exception {
            return call("/checkout/v2/pay", "{\"merchantOrderId\":" + jstr(merchantOrderId) + ",\"amount\":" + paise + ",\"expireAfter\":1200,"
                + "\"paymentFlow\":{\"type\":\"PG_CHECKOUT\",\"merchantUrls\":{\"redirectUrl\":" + jstr(redirectUrl) + "}}}");
        }
        static Object status(String merchantOrderId) throws Exception {
            return call("/checkout/v2/order/" + merchantOrderId + "/status?details=false&errorContext=true", null);
        }
        static Object refund(String merchantRefundId, String originalMerchantOrderId, long paise) throws Exception {
            return call("/payments/v2/refund", "{\"merchantRefundId\":" + jstr(merchantRefundId) + ",\"originalMerchantOrderId\":"
                + jstr(originalMerchantOrderId) + ",\"amount\":" + paise + "}");
        }
        static Object refundStatus(String merchantRefundId) throws Exception {
            return call("/payments/v2/refund/" + merchantRefundId + "/status", null);
        }
    }

    static final long[] CHECK_GAP_SEC = {3, 3, 4, 10, 10, 30, 60, 120, 300};
    static String stamp() { return Long.toString(System.currentTimeMillis() / 1000, 36); }
    static String firstText(String... xs) { for (String x : xs) if (x != null) return x; return null; }
    static Attempt last(Order o) { return o.tries.isEmpty() ? null : o.tries.get(o.tries.size() - 1); }
    static String publicUrl(String origin) {
        String b = RealSender.env("PUBLIC_URL");
        return (b != null ? b : origin).replaceAll("/+$", "");
    }

    /** POST /api/orders/{id}/pay with real payments on: create a PhonePe payment page, or reuse the pending one. */
    static Object[] startRealPayment(Order o, String origin) {
        Attempt a;
        synchronized (LOCK) {
            if (PhonePe.live() && RealSender.env("PUBLIC_URL") == null) {
                log("Live payments need PUBLIC_URL (your site's https address). Payment not started.");
                return new Object[]{503, json("error", "CONFIG_MISSING", "message", "The shop is not fully set up for live payments yet. No money was taken.")};
            }
            Attempt cur = last(o);
            if (cur != null && cur.state.equals("PENDING")) {
                if (System.currentTimeMillis() < cur.expireAt - 60_000)
                    return new Object[]{200, json("orderId", o.id, "status", "REDIRECT", "redirectUrl", cur.redirectUrl, "merchantOrderId", cur.merchantOrderId,
                        "note", "Same payment page as before, not a new payment")};
                return new Object[]{409, json("error", "PAYMENT_PENDING", "status", o.status,
                    "message", "Your last payment is still being confirmed by PhonePe. Check the status instead of paying again.")};
            }
            Object[] g = gate();
            if (g != null) return g;
            a = new Attempt();
            a.merchantOrderId = o.id + "-" + (o.tries.size() + 1) + "-" + stamp();   // unique even if order numbers restart
            o.tries.add(a);
            o.status = "STARTING_PAYMENT";
            log("Payment Service: creating PhonePe payment " + a.merchantOrderId + " for " + rupees(o.amountPaise)
                + (PhonePe.live() ? " (LIVE: real money)" : " (sandbox: test money)"));
        }
        try {
            Object r = PhonePe.create(a.merchantOrderId, o.amountPaise, publicUrl(origin) + "/?order=" + o.id + "&pg=return");
            synchronized (LOCK) {
                a.pgOrderId = Json.text(r, "orderId");
                a.redirectUrl = Json.text(r, "redirectUrl");
                a.expireAt = Json.num(r, System.currentTimeMillis() + 1_200_000, "expireAt");
                if (a.redirectUrl == null || !a.redirectUrl.startsWith("https://") && PhonePe.env("PHONEPE_BASE_URL") == null)
                    throw new PhonePe.PgException(0, "NO_REDIRECT_URL", "PhonePe did not return a payment page");
                a.state = "PENDING";
                a.nextCheck = System.currentTimeMillis() + 3000;
                o.status = "AWAITING_PAYMENT";
                gatewayOk();
                savePayments();
                log("PhonePe: payment page ready for " + a.merchantOrderId + ", customer sent to PhonePe");
                return new Object[]{200, json("orderId", o.id, "status", "REDIRECT", "redirectUrl", a.redirectUrl, "merchantOrderId", a.merchantOrderId, "live", PhonePe.live())};
            }
        } catch (Exception e) {
            synchronized (LOCK) {
                a.state = "NOT_STARTED";
                a.errorCode = PhonePe.why(e);
                a.nextCheck = System.currentTimeMillis() + 30_000;   // check once later in case PhonePe created it before the error
                o.status = "PAYMENT_FAILED";
                recordFailure("PhonePe could not start the payment (" + a.errorCode + ")");
                savePayments();
                return new Object[]{503, json("error", "GATEWAY_ERROR", "message", "PhonePe could not start the payment. No money was taken. Try again in a moment.")};
            }
        }
    }

    /** Applies PhonePe's Order Status answer. Call while holding LOCK. */
    static void applyStatus(Order o, Attempt a, Object r) {
        String st = Json.text(r, "state");
        a.checks++;
        if ("COMPLETED".equals(st)) {
            if (a.state.equals("COMPLETED")) return;           // the webhook and the poller can both report it
            a.state = "COMPLETED";
            a.transactionId = Json.text(r, "paymentDetails", "last", "transactionId");
            a.paymentMode = Json.text(r, "paymentDetails", "last", "paymentMode");
            a.nextCheck = 0;
            if (o.paidBy != null || o.status.equals("CANCELLED")) {
                String why = o.paidBy != null ? "the customer paid twice for " + o.id : "the payment arrived after " + o.id + " was cancelled";
                log("PhonePe: " + a.merchantOrderId + " COMPLETED, but " + why + ". Refunding " + rupees(o.amountPaise) + " automatically");
                queueRefund(o, a, why, false);
            } else {
                o.status = "PAID";
                o.paidBy = a.merchantOrderId;
                o.paymentId = a.transactionId != null ? a.transactionId : a.pgOrderId;
                paid++;
                log("PhonePe: " + a.merchantOrderId + " COMPLETED (" + (a.paymentMode != null ? a.paymentMode : "payment") + ", " + o.paymentId + "). Order " + o.id + " paid");
                log("Delivery Service: shipment created for " + o.id);
            }
        } else if ("FAILED".equals(st)) {
            if (a.state.equals("FAILED")) return;
            a.state = "FAILED";
            a.nextCheck = 0;
            a.errorCode = firstText(Json.text(r, "paymentDetails", "last", "errorCode"), Json.text(r, "errorCode"), Json.text(r, "errorContext", "errorCode"));
            if (last(o) == a && (o.status.equals("AWAITING_PAYMENT") || o.status.equals("PAYMENT_FAILED"))) o.status = "PAYMENT_FAILED";
            log("PhonePe: " + a.merchantOrderId + " FAILED" + (a.errorCode != null ? " (" + a.errorCode + ")" : "")
                + ". If money left the customer's account, PhonePe and the bank reverse it automatically");
        } else {
            if (a.state.equals("NOT_STARTED")) a.state = "PENDING";
            long age = System.currentTimeMillis() - a.created;
            if (age > 48L * 3_600_000) {
                a.state = "UNKNOWN"; a.nextCheck = 0;
                log("PhonePe: " + a.merchantOrderId + " still pending after 48 h. Check it in the PhonePe Business Dashboard");
            } else a.nextCheck = System.currentTimeMillis() + 1000 * CHECK_GAP_SEC[Math.min(a.checks, CHECK_GAP_SEC.length - 1)];
        }
        savePayments();
    }

    /** Asks PhonePe for the real status of one payment try (network call: do not hold LOCK). */
    static void checkAttempt(Order o, Attempt a) {
        try {
            Object r = PhonePe.status(a.merchantOrderId);
            synchronized (LOCK) { applyStatus(o, a, r); }
        } catch (Exception e) {
            synchronized (LOCK) {
                a.checks++;
                if (a.state.equals("NOT_STARTED") && e instanceof PhonePe.PgException p && p.status / 100 == 4) {
                    a.state = "FAILED"; a.nextCheck = 0;           // PhonePe never created it: nothing to pay or refund
                } else {
                    a.nextCheck = System.currentTimeMillis() + 15_000;
                    log("PhonePe status check for " + a.merchantOrderId + " failed (" + PhonePe.why(e) + "), trying again in 15 s");
                }
                savePayments();
            }
        }
    }

    /** Puts a refund in the queue; the reconciler sends it. Call while holding LOCK. */
    static Refund queueRefund(Order o, Attempt a, String reason, boolean fullOrder) {
        for (Refund f : o.refunds)
            if (f.originalMerchantOrderId.equals(a.merchantOrderId) && !f.state.equals("FAILED")) return f;   // already refunding or refunded
        Refund f = new Refund();
        f.merchantRefundId = o.id + "-R" + (o.refunds.size() + 1) + "-" + stamp();
        f.originalMerchantOrderId = a.merchantOrderId;
        f.amount = o.amountPaise;
        f.reason = reason;
        f.fullOrder = fullOrder;
        f.nextCheck = System.currentTimeMillis();
        o.refunds.add(f);
        if (fullOrder) o.status = "REFUNDING";
        savePayments();
        return f;
    }

    /** Sends or checks one refund (network call: do not hold LOCK). Same merchantRefundId on every retry. */
    static void processRefund(Order o, Refund f) {
        try {
            Object r;
            if (f.state.equals("STARTING") && f.checks > 0) {
                try { r = PhonePe.refundStatus(f.merchantRefundId); }   // the last send may have reached PhonePe
                catch (PhonePe.PgException p) { if (p.status != 404 && p.status != 400) throw p; r = PhonePe.refund(f.merchantRefundId, f.originalMerchantOrderId, f.amount); }
            } else if (f.state.equals("STARTING")) r = PhonePe.refund(f.merchantRefundId, f.originalMerchantOrderId, f.amount);
            else r = PhonePe.refundStatus(f.merchantRefundId);
            synchronized (LOCK) {
                f.checks++;
                if (Json.text(r, "refundId") != null) f.refundId = Json.text(r, "refundId");
                String st = java.util.Objects.requireNonNullElse(Json.text(r, "state"), "PENDING");
                if (st.equals("COMPLETED")) {
                    f.state = "COMPLETED"; f.nextCheck = 0;
                    if (f.fullOrder) o.status = "REFUNDED";
                    log("PhonePe: refund " + f.merchantRefundId + " of " + rupees(f.amount) + " COMPLETED (" + f.reason + ")");
                } else if (st.equals("FAILED")) {
                    f.state = "FAILED"; f.nextCheck = 0;
                    f.errorCode = Json.text(r, "errorCode");
                    if (f.fullOrder) o.status = "REFUND_FAILED";
                    log("PhonePe: refund " + f.merchantRefundId + " FAILED" + (f.errorCode != null ? " (" + f.errorCode + ")" : "") + ". Start it again from the admin refund button");
                } else {
                    if (f.state.equals("STARTING")) log("PhonePe: refund " + f.merchantRefundId + " of " + rupees(f.amount) + " accepted, waiting for the bank");
                    f.state = "PENDING";
                    f.nextCheck = System.currentTimeMillis() + 1000L * (f.checks < 3 ? 30 : f.checks < 6 ? 300 : 900);
                }
                savePayments();
            }
        } catch (Exception e) {
            synchronized (LOCK) {
                f.checks++;
                f.nextCheck = System.currentTimeMillis() + 30_000;
                log("PhonePe refund " + f.merchantRefundId + ": no clear answer (" + PhonePe.why(e) + "), checking again in 30 s with the same refund ID");
                savePayments();
            }
        }
    }

    /** Background reconciler: keeps checking pending payments and refunds. */
    static void reconcile() {
        if (!PhonePe.enabled()) return;
        java.util.List<Object[]> due = new java.util.ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            for (Order o : ORDERS.values()) {
                for (Attempt a : o.tries)
                    if ((a.state.equals("PENDING") || a.state.equals("NOT_STARTED") && a.checks < 3) && a.nextCheck > 0 && a.nextCheck <= now) due.add(new Object[]{o, a});
                for (Refund f : o.refunds)
                    if ((f.state.equals("STARTING") || f.state.equals("PENDING")) && f.nextCheck > 0 && f.nextCheck <= now) due.add(new Object[]{o, f});
            }
        }
        for (Object[] d : due) {
            if (d[1] instanceof Attempt a) checkAttempt((Order) d[0], a);
            else processRefund((Order) d[0], (Refund) d[1]);
        }
    }

    /** PhonePe webhook: only trusted when the Authorization header matches, and even then only used to trigger a status check. */
    static int webhook(String auth, String body) {
        String u = RealSender.env("PHONEPE_WEBHOOK_USER"), pw = RealSender.env("PHONEPE_WEBHOOK_PASS");
        String h = auth == null ? "" : auth.trim();
        if (h.regionMatches(true, 0, "SHA256", 0, 6)) h = h.substring(6).trim();
        if (u == null || pw == null || !same(sha256Hex(u + ":" + pw), h.toLowerCase())) {
            synchronized (LOCK) { log("PhonePe webhook rejected: wrong or missing Authorization"); }
            return 401;
        }
        Object j = Json.parse(body);
        String event = java.util.Objects.requireNonNullElse(Json.text(j, "event"), "");
        String mo = java.util.Objects.requireNonNullElse(Json.text(j, "payload", "merchantOrderId"),
            java.util.Objects.requireNonNullElse(Json.text(j, "payload", "originalMerchantOrderId"), java.util.Objects.requireNonNullElse(Json.text(j, "originalMerchantOrderId"), "")));
        String mr = java.util.Objects.requireNonNullElse(Json.text(j, "payload", "merchantRefundId"), java.util.Objects.requireNonNullElse(Json.text(j, "merchantRefundId"), ""));
        Order o; Attempt a = null; Refund f = null;
        synchronized (LOCK) {
            o = null;
            for (Order x : ORDERS.values()) {
                for (Attempt t : x.tries) if (t.merchantOrderId.equals(mo)) { o = x; a = t; }
                for (Refund t : x.refunds) if (t.merchantRefundId.equals(mr)) { o = x; f = t; }
            }
            log("PhonePe webhook " + event + " for " + (mo.isEmpty() ? mr : mo) + (o == null ? " (unknown order, ignored)" : ", confirming with the status API"));
        }
        final Order fo = o; final Attempt fa = a; final Refund ff = f;
        if (fa != null) BACKGROUND.submit(() -> checkAttempt(fo, fa));
        else if (ff != null && !ff.state.equals("COMPLETED")) BACKGROUND.submit(() -> processRefund(fo, ff));
        return 200;
    }
    static final java.util.concurrent.ExecutorService BACKGROUND = Executors.newSingleThreadExecutor();

    // ---- admin lock: with live payments (or ADMIN_TOKEN set) the admin controls need the X-Admin-Token header
    static boolean adminLocked() { return PhonePe.live() || RealSender.env("ADMIN_TOKEN") != null; }
    static boolean adminOk(String token) { return !adminLocked() || same(RealSender.env("ADMIN_TOKEN"), token); }

    // ---- payment records survive restarts
    static Path paymentsFile() { String f = RealSender.env("PAYMENTS_FILE"); return Path.of(f == null ? "payments.json" : f); }

    /** Call while holding LOCK. */
    static void savePayments() {
        if (!PhonePe.enabled()) return;
        StringBuilder sb = new StringBuilder("{\"seq\":" + seq + ",\"orders\":[");
        boolean first = true;
        for (Order o : ORDERS.values()) {
            if (o.tries.isEmpty()) continue;
            java.util.List<String> ts = new java.util.ArrayList<>(), rs = new java.util.ArrayList<>();
            for (Attempt a : o.tries) ts.add(json("merchantOrderId", a.merchantOrderId, "pgOrderId", a.pgOrderId, "state", a.state, "transactionId", a.transactionId,
                "paymentMode", a.paymentMode, "errorCode", a.errorCode, "created", a.created, "expireAt", a.expireAt, "checks", a.checks));
            for (Refund f : o.refunds) rs.add(json("merchantRefundId", f.merchantRefundId, "originalMerchantOrderId", f.originalMerchantOrderId, "refundId", f.refundId,
                "state", f.state, "reason", f.reason, "errorCode", f.errorCode, "amount", f.amount, "created", f.created, "checks", f.checks, "fullOrder", f.fullOrder));
            sb.append(first ? "" : ",").append(json("id", o.id, "status", o.status, "amountPaise", o.amountPaise, "paymentId", o.paymentId, "paidBy", o.paidBy,
                "tries", "[" + String.join(",", ts) + "]", "refunds", "[" + String.join(",", rs) + "]"));
            first = false;
        }
        try {
            Path f = paymentsFile(), tmp = Path.of(f + ".tmp");
            Files.writeString(tmp, sb.append("]}").toString());
            Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            System.out.println("[service] Could not save payment records: " + e.getMessage());
        }
    }

    static void loadPayments() {
        Path f = paymentsFile();
        if (!PhonePe.enabled() || !Files.exists(f)) return;
        try {
            Object j = Json.parse(Files.readString(f));
            seq = (int) Math.max(seq, Json.num(j, seq, "seq"));
            Object list = Json.get(j, "orders");
            if (!(list instanceof java.util.List<?> os)) return;
            long now = System.currentTimeMillis();
            for (Object x : os) {
                Order o = new Order();
                o.id = Json.text(x, "id"); o.status = Json.text(x, "status"); o.amountPaise = Json.num(x, pricePaise(), "amountPaise");
                o.paymentId = Json.text(x, "paymentId"); o.paidBy = Json.text(x, "paidBy");
                if (Json.get(x, "tries") instanceof java.util.List<?> ts) for (Object t : ts) {
                    Attempt a = new Attempt();
                    a.merchantOrderId = Json.text(t, "merchantOrderId"); a.pgOrderId = Json.text(t, "pgOrderId"); a.state = Json.text(t, "state");
                    a.transactionId = Json.text(t, "transactionId"); a.paymentMode = Json.text(t, "paymentMode"); a.errorCode = Json.text(t, "errorCode");
                    a.created = Json.num(t, now, "created"); a.expireAt = Json.num(t, now, "expireAt"); a.checks = (int) Json.num(t, 0, "checks");
                    if (a.state.equals("PENDING") || a.state.equals("STARTING")) { a.state = "PENDING"; a.nextCheck = now + 2000; }
                    o.tries.add(a);
                }
                if (Json.get(x, "refunds") instanceof java.util.List<?> rs) for (Object t : rs) {
                    Refund r = new Refund();
                    r.merchantRefundId = Json.text(t, "merchantRefundId"); r.originalMerchantOrderId = Json.text(t, "originalMerchantOrderId");
                    r.refundId = Json.text(t, "refundId"); r.state = Json.text(t, "state"); r.reason = Json.text(t, "reason"); r.errorCode = Json.text(t, "errorCode");
                    r.amount = Json.num(t, o.amountPaise, "amount"); r.created = Json.num(t, now, "created"); r.checks = Math.max(1, (int) Json.num(t, 1, "checks"));
                    r.fullOrder = Boolean.TRUE.equals(Json.get(t, "fullOrder"));
                    if (r.state.equals("STARTING") || r.state.equals("PENDING")) r.nextCheck = now + 2000;
                    o.refunds.add(r);
                }
                ORDERS.put(o.id, o);
            }
            System.out.println("[service] Loaded " + os.size() + " orders with payments from " + f);
        } catch (Exception e) {
            System.out.println("[service] Could not read " + f + ": " + e.getMessage());
        }
    }

    static String paymentJson(Order o) {
        Attempt a = last(o);
        java.util.List<String> rs = new java.util.ArrayList<>();
        for (Refund f : o.refunds) rs.add(json("merchantRefundId", f.merchantRefundId, "state", f.state, "amount", f.amount, "reason", f.reason));
        return json("merchantOrderId", a == null ? null : a.merchantOrderId, "state", a == null ? null : a.state, "mode", a == null ? null : a.paymentMode,
            "errorCode", a == null ? null : a.errorCode, "canResume", a != null && a.state.equals("PENDING") && System.currentTimeMillis() < a.expireAt - 60_000,
            "live", PhonePe.live(), "refunds", "[" + String.join(",", rs) + "]");
    }

    static Object[] route(String method, String path, String body, String network, String origin, String adminToken) throws InterruptedException {
        if (path.startsWith("/api/admin/") || path.matches("^/api/orders/[\\w-]+/refund$") || PhonePe.live() && path.equals("/api/demo/log")) {
            if (!adminOk(adminToken)) return new Object[]{RealSender.env("ADMIN_TOKEN") == null ? 403 : 401,
                json("error", "ADMIN_ONLY", "message", "Admin controls are locked on this server")};
        }
        if (method.equals("GET") && path.equals("/api/config")) {
            synchronized (LOCK) {
                return new Object[]{200, json("realPayments", PhonePe.enabled(), "live", PhonePe.live(),
                    "env", PhonePe.live() ? "production" : PhonePe.enabled() ? "sandbox" : "simulation",
                    "pricePaise", pricePaise(), "product", productName(), "adminLocked", adminLocked(),
                    "otp", PhonePe.live() && !RealSender.smsEnabled() ? "skipped" : RealSender.smsEnabled() ? "sms" : "demo",
                    "merchant", RealSender.env("MERCHANT_NAME"))};
            }
        }
        Matcher m = Pattern.compile("^/api/orders/([\\w-]+)(/.*)?$").matcher(path);

        if (method.equals("POST") && path.equals("/api/orders")) {
            synchronized (LOCK) {
                String mode = mode(body), phone = normPhone(field(body, "phone"));
                if (phone == null && needsPhone(mode)) {
                    log("Order rejected: invalid mobile number");
                    return new Object[]{400, json("error", "INVALID_PHONE", "message", "Enter a 10-digit Indian mobile number starting with 6-9")};
                }
                Order o = new Order();
                o.id = "ORD-" + (++seq);
                o.phone = phone;
                ORDERS.put(o.id, o);
                ordersPlaced++;
                if (PhonePe.live() && !RealSender.smsEnabled()) {
                    // Live shop without real SMS: the OTP could only be shown on this page, which would make it useless.
                    // The customer's UPI PIN / card OTP at PhonePe protects the payment instead.
                    o.status = "OTP_VERIFIED";
                    log("Order " + o.id + " created for " + rupees(o.amountPaise) + ". OTP step skipped (no real SMS set up), PhonePe asks for the UPI PIN");
                    return new Object[]{201, json("orderId", o.id, "status", o.status, "otpSkipped", true, "amountPaise", o.amountPaise)};
                }
                log("Order " + o.id + " created for " + (phone != null ? maskPhone(phone) : "a customer without SMS") + ", waiting for OTP");
                sendOtp(o, mode);
                return new Object[]{201, json("orderId", o.id, "status", o.status, "otpExpiresInSec", OTP_TTL_MS / 1000, "notify", o.mode, "to", maskPhone(phone), "realSms", o.realSms)};
            }
        }

        if (m.matches()) {
            Order o;
            String sub = m.group(2) == null ? "" : m.group(2);
            synchronized (LOCK) { o = ORDERS.get(m.group(1)); }
            if (o == null) return new Object[]{404, json("error", "ORDER_NOT_FOUND")};

            if (method.equals("GET") && sub.equals("/otp/status")) {
                synchronized (LOCK) {
                    long now = System.currentTimeMillis();
                    java.util.List<String> chans = new java.util.ArrayList<>();
                    for (Msg x : o.msgs) {
                        boolean waiting = x.status.equals("QUEUED") && x.since == -1 && x.warned;
                        String st = x.status.equals("DELIVERED") ? "DELIVERED" : x.status.equals("STANDBY") ? "STANDBY" : waiting ? "WAITING_FOR_PHONE" : "SENDING";
                        chans.add(json("channel", x.channel, "status", st, "reason", waiting ? why(x.channel) : null,
                            "sec", ((x.deliveredAt > 0 ? x.deliveredAt : now) - x.created) / 1000, "deliveredAt", x.deliveredAt > 0 ? x.deliveredAt : null));
                    }
                    return new Object[]{200, json("orderId", o.id, "orderStatus", o.status, "mode", o.mode, "to", maskPhone(o.phone),
                        "channels", "[" + String.join(",", chans) + "]",
                        "fallbackInSec", o.mode.equals("auto") && !o.fellBack ? Math.max(0, (FALLBACK_MS - (now - o.sentAt) + 999) / 1000) : null,
                        "otpExpiresInSec", Math.max(0, (o.otpExpires - now + 999) / 1000),
                        "attemptsLeft", o.attempts, "resendsLeft", MAX_RESENDS - o.resends)};
                }
            }
            if (method.equals("GET") && sub.isEmpty()) {
                Attempt due = null;
                synchronized (LOCK) {
                    Attempt cur = last(o);
                    if (PhonePe.enabled() && cur != null && cur.state.equals("PENDING") && System.currentTimeMillis() - o.lastSync > 2000) {
                        due = cur; o.lastSync = System.currentTimeMillis();
                    }
                }
                if (due != null) checkAttempt(o, due);       // ask PhonePe now, the customer is waiting
                synchronized (LOCK) {
                    return new Object[]{200, json("orderId", o.id, "status", o.status, "paymentId", o.paymentId, "amountPaise", o.amountPaise,
                        "payment", o.tries.isEmpty() ? null : "[" + paymentJson(o) + "]")};
                }
            }
            if (method.equals("POST") && sub.equals("/refund")) {
                synchronized (LOCK) {
                    if (!PhonePe.enabled()) return new Object[]{409, json("error", "NO_REAL_PAYMENTS")};
                    Attempt paidTry = null;
                    for (Attempt a : o.tries) if (a.merchantOrderId.equals(o.paidBy)) paidTry = a;
                    if (paidTry == null) return new Object[]{409, json("error", "NOT_PAID", "status", o.status)};
                    Refund f = queueRefund(o, paidTry, "refund requested by the shop", true);
                    log("Refund " + f.merchantRefundId + " of " + rupees(f.amount) + " for " + o.id + " queued");
                    return new Object[]{202, json("orderId", o.id, "status", o.status, "merchantRefundId", f.merchantRefundId, "refundState", f.state)};
                }
            }
            if (method.equals("POST") && sub.equals("/otp/resend")) {
                synchronized (LOCK) {
                    if (!o.status.equals("OTP_PENDING")) return new Object[]{409, json("error", "NOT_WAITING_FOR_OTP", "status", o.status)};
                    if (o.resends >= MAX_RESENDS) return new Object[]{429, json("error", "TOO_MANY_RESENDS")};
                    String rm = mode(body);
                    if (o.phone == null && needsPhone(rm)) return new Object[]{400, json("error", "NO_PHONE_FOR_SMS", "message", "No mobile number on this order")};
                    o.resends++;
                    sendOtp(o, rm);
                    return new Object[]{200, json("status", "OTP_SENT", "otpExpiresInSec", OTP_TTL_MS / 1000, "notify", o.mode, "to", maskPhone(o.phone), "realSms", o.realSms)};
                }
            }
            if (method.equals("POST") && sub.equals("/otp")) {
                String otp = field(body, "otp");
                boolean tryTwilio, approved = false;
                String phone;
                synchronized (LOCK) {
                    tryTwilio = o.realSms && otp != null && !otp.equals(o.otp) && o.status.equals("OTP_PENDING")
                        && System.currentTimeMillis() <= o.otpExpires;
                    phone = o.phone;
                }
                if (tryTwilio) approved = RealSender.checkVerify(phone, otp);   // code from the real SMS
                synchronized (LOCK) {
                    if (!o.status.equals("OTP_PENDING")) return new Object[]{409, json("error", "NOT_WAITING_FOR_OTP", "status", o.status)};
                    if (System.currentTimeMillis() > o.otpExpires) return new Object[]{410, json("error", "OTP_EXPIRED")};
                    if (otp == null || (!otp.equals(o.otp) && !approved)) {
                        o.attempts--;
                        otpFailed++;
                        log("Wrong OTP for " + o.id + ", " + o.attempts + " attempts left");
                        if (o.attempts <= 0) {
                            o.status = "CANCELLED";
                            return new Object[]{423, json("error", "ORDER_LOCKED", "status", "CANCELLED")};
                        }
                        return new Object[]{401, json("error", "WRONG_OTP", "attemptsLeft", o.attempts)};
                    }
                    o.status = "OTP_VERIFIED";
                    o.otp = null;
                    log("OTP verified for " + o.id + (approved ? " (code from the real SMS, approved by Twilio Verify)" : ""));
                    return new Object[]{200, json("orderId", o.id, "status", "OTP_VERIFIED")};
                }
            }
            if (method.equals("POST") && sub.equals("/pay")) {
                synchronized (LOCK) {
                    if (o.status.equals("PAID")) return new Object[]{200, json("orderId", o.id, "status", "PAID", "paymentId", o.paymentId, "note", "Already paid, not charged again")};
                    if (o.status.equals("PROCESSING")) return new Object[]{202, json("orderId", o.id, "status", "PROCESSING")};
                    if (PhonePe.enabled()) {
                        if (o.status.equals("REFUNDING") || o.status.equals("REFUNDED") || o.status.equals("REFUND_FAILED") || o.status.equals("STARTING_PAYMENT"))
                            return new Object[]{409, json("error", "NOT_PAYABLE", "status", o.status)};
                        if (!o.status.equals("OTP_VERIFIED") && !o.status.equals("PAYMENT_FAILED") && !o.status.equals("AWAITING_PAYMENT"))
                            return new Object[]{403, json("error", "OTP_REQUIRED", "status", o.status)};
                    } else if (!o.status.equals("OTP_VERIFIED")) return new Object[]{403, json("error", "OTP_REQUIRED", "status", o.status)};
                }
                if (PhonePe.enabled()) return startRealPayment(o, origin);
                return charge(o, "3G".equals(network));
            }
            if (method.equals("POST") && sub.equals("/cancel")) {
                synchronized (LOCK) {
                    if (o.status.equals("PAID") || o.status.startsWith("REFUND")) return new Object[]{409, json("error", "ALREADY_PAID")};
                    o.status = "CANCELLED";      // a payment that still completes later is refunded automatically
                    return new Object[]{200, json("status", "CANCELLED")};
                }
            }
        }

        synchronized (LOCK) {
            if (method.equals("GET") && path.equals("/api/dashboard")) {
                return new Object[]{200, json("payment", paymentState(), "circuit", breaker, "consecutiveFailures", consecutive,
                    "threshold", THRESHOLD, "orders", ordersPlaced, "paid", paid, "failures", failures, "recoveries", recoveries,
                    "blocked", blocked, "otpSent", otpSent, "otpFailed", otpFailed, "msgDelivered", msgDelivered,
                    "msgWaiting", OUTBOX.stream().filter(s -> s.status.equals("QUEUED") && s.since == -1).count(), "fallbacks", fallbacks,
                    "phoneSignal", phoneSignal, "phoneWifi", phoneWifi, "realSms", RealSender.smsEnabled(), "realTelegram", RealSender.telegramEnabled(),
                    "payments", PhonePe.live() ? "PHONEPE_LIVE" : PhonePe.enabled() ? "PHONEPE_SANDBOX" : "SIMULATED",
                    "refunds", ORDERS.values().stream().mapToLong(x -> x.refunds.stream().filter(f -> f.state.equals("COMPLETED")).count()).sum(),
                    "paymentsPending", ORDERS.values().stream().filter(x -> x.status.equals("AWAITING_PAYMENT")).count(),
                    "cooldownLeftSec", breaker.equals("OPEN") ? (cooldownLeft() + 999) / 1000 : 0)};
            }
            if (method.equals("GET") && path.equals("/api/demo/sms")) {
                if (PhonePe.live()) return new Object[]{200, "{\"messages\":[]}"};   // never show OTPs on a live shop page
                return new Object[]{200, "{\"messages\":[" + String.join(",", SMS) + "]}"};
            }
            if (method.equals("GET") && path.equals("/api/demo/log")) {
                return new Object[]{200, "{\"lines\":[" + String.join(",", LOGS) + "]}"};
            }
            if (method.equals("POST") && path.equals("/api/admin/payment")) {
                String st = field(body, "state");
                if ("busy".equals(st) && !busy) { busy = true; busyHits = 0; log("Payment Service is now BUSY"); }
                else if ("crash".equals(st) && healthy) { healthy = false; log("Payment Service crashed"); }
                else if ("healthy".equals(st) && (!healthy || busy)) { healthy = true; busy = false; recoveries++; log("Payment Service restored"); }
                else if ("busyMode".equals(st)) busyRecovers = !"stay".equals(field(body, "mode"));
                return new Object[]{200, json("payment", paymentState())};
            }
            if (method.equals("POST") && path.equals("/api/admin/phone")) {
                String sig = field(body, "signal");
                if ("good".equals(sig) || "weak".equals(sig) || "none".equals(sig)) {
                    phoneSignal = sig;
                    log("Customer phone network: " + sig);
                    gatewayTick();
                }
                return new Object[]{200, json("phoneSignal", phoneSignal)};
            }
            if (method.equals("POST") && path.equals("/api/admin/wifi")) {
                phoneWifi = "on".equals(field(body, "wifi"));
                log("Customer phone Wi-Fi " + (phoneWifi ? "on" : "off"));
                gatewayTick();
                return new Object[]{200, json("phoneWifi", phoneWifi)};
            }
            if (method.equals("POST") && path.equals("/api/admin/breaker-demo")) {
                while (breaker.equals("CLOSED")) recordFailure("Demonstration failure");
                return new Object[]{200, json("circuit", breaker)};
            }
            if (method.equals("POST") && path.equals("/api/admin/reset")) {
                healthy = true; busy = false; busyRecovers = true; busyHits = 0;
                breaker = "CLOSED"; openedAt = 0; consecutive = 0;
                failures = recoveries = ordersPlaced = paid = blocked = otpSent = otpFailed = msgDelivered = fallbacks = 0;
                phoneSignal = "good"; phoneWifi = false;
                ORDERS.values().removeIf(x -> x.tries.isEmpty());   // never forget orders that have real payment records
                SMS.clear(); OUTBOX.clear(); LOGS.clear();
                log("Services reset");
                return new Object[]{200, json("ok", true)};
            }
        }
        return new Object[]{404, json("error", "NOT_FOUND")};
    }

    // ---------------------------------------------------------------- server

    /** Fills the shop details into the policy pages from env vars, so nobody has to edit the HTML. */
    static String fillPolicy(String html) {
        String[][] keys = {{"MERCHANT_NAME", "[set MERCHANT_NAME]"}, {"MERCHANT_EMAIL", "[set MERCHANT_EMAIL]"}, {"MERCHANT_PHONE", "[set MERCHANT_PHONE]"},
            {"MERCHANT_ADDRESS", "[set MERCHANT_ADDRESS]"}, {"CITY", "[set CITY]"}, {"SHIP_DAYS", "2"}, {"UPDATED", "[set POLICY_UPDATED]"}};
        for (String[] k : keys) {
            String v = RealSender.env(k[0].equals("UPDATED") ? "POLICY_UPDATED" : k[0]);
            html = html.replace("{{" + k[0] + "}}", escapeHtml(v != null ? v : k[1]));
        }
        return html.replace("{{PRODUCT}}", escapeHtml(productName())).replace("{{PRICE}}", escapeHtml(rupees(pricePaise()).replace("Rs ", "Rs. ")));
    }
    static String escapeHtml(String s) { return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;"); }

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.setExecutor(Executors.newCachedThreadPool());   // slow payments don't block other requests

        loadPayments();
        server.createContext("/api/", ex -> {
            try {
                if (ex.getRequestMethod().equals("OPTIONS")) { send(ex, 200, "", "text/plain"); return; }
                String body;
                try (InputStream in = ex.getRequestBody()) { body = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                String path = ex.getRequestURI().getPath();
                if (path.equals("/api/phonepe/webhook") && ex.getRequestMethod().equals("POST")) {
                    int code = webhook(ex.getRequestHeaders().getFirst("Authorization"), body);
                    send(ex, code, json("ok", code == 200), "application/json");
                    return;
                }
                String proto = java.util.Objects.requireNonNullElse(ex.getRequestHeaders().getFirst("X-Forwarded-Proto"), "http");
                String host = java.util.Objects.requireNonNullElse(ex.getRequestHeaders().getFirst("Host"), "localhost:" + port);
                Object[] r = route(ex.getRequestMethod(), path, body,
                    ex.getRequestHeaders().getFirst("X-Network"), proto + "://" + host, ex.getRequestHeaders().getFirst("X-Admin-Token"));
                send(ex, (Integer) r[0], (String) r[1], "application/json");
            } catch (Exception e) {
                send(ex, 500, json("error", "SERVER_ERROR"), "application/json");
            }
        });

        Map<String, String> pages = Map.of("/", "client.html", "/terms", "terms.html", "/refund-policy", "refund-policy.html",
            "/privacy", "privacy.html", "/contact", "contact.html");
        server.createContext("/", ex -> {
            String file = pages.get(ex.getRequestURI().getPath().replaceAll("\\.html$", "").replaceAll("(.)/$", "$1"));
            Path page = file == null ? null : Path.of(file);
            if (page == null || !Files.exists(page)) {
                send(ex, 404, "Not found", "text/plain");
                return;
            }
            String html = Files.readString(page);
            if (!file.equals("client.html")) html = fillPolicy(html);
            send(ex, 200, html, "text/html; charset=utf-8");
        });

        Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate(() -> {
            synchronized (LOCK) { gatewayTick(); }
        }, 250, 250, java.util.concurrent.TimeUnit.MILLISECONDS);
        Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(() -> {
            try { reconcile(); } catch (Exception e) { System.out.println("[service] reconcile error: " + e); }
        }, 2, 2, java.util.concurrent.TimeUnit.SECONDS);

        server.start();
        System.out.println("Smart Payment Safety Simulator running on http://localhost:" + port);
        System.out.println("Payments: " + (PhonePe.live() ? "PHONEPE LIVE - REAL MONEY (" + rupees(pricePaise()) + " per order)"
            : PhonePe.enabled() ? "PhonePe SANDBOX - test money only (" + rupees(pricePaise()) + ")" : "simulated, no real payments"));
        if (PhonePe.live()) {
            if (RealSender.env("PUBLIC_URL") == null) System.out.println("WARNING: set PUBLIC_URL to your https address, live payments stay off until you do");
            if (RealSender.env("ADMIN_TOKEN") == null) System.out.println("WARNING: ADMIN_TOKEN is not set, so admin controls and refunds are disabled");
            if (RealSender.env("PHONEPE_WEBHOOK_USER") == null) System.out.println("Note: no webhook credentials; payments are confirmed by status polling only");
        }
        System.out.println("Real SMS: " + (RealSender.verifyEnabled() ? "ON (Twilio Verify)" : RealSender.messagesEnabled() ? "ON (Twilio Messages)" : "off")
            + " | Real Telegram: " + (RealSender.telegramEnabled() ? "ON" : "off"));
    }
}
