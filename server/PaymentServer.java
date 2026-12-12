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
 * Simulation only: no real payment. OTP messages are shown on the demo phone by GET /api/demo/sms.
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
            else sb.append('"').append(String.valueOf(v).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append('}').toString();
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

    /** Order Service -> Payment Service, through the circuit breaker. Returns {status, body}. */
    static Object[] charge(Order o, boolean slowNetwork) throws InterruptedException {
        synchronized (LOCK) {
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

    static Object[] route(String method, String path, String body, String network) throws InterruptedException {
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
                synchronized (LOCK) { return new Object[]{200, json("orderId", o.id, "status", o.status, "paymentId", o.paymentId)}; }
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
                    if (!o.status.equals("OTP_VERIFIED")) return new Object[]{403, json("error", "OTP_REQUIRED", "status", o.status)};
                }
                return charge(o, "3G".equals(network));
            }
            if (method.equals("POST") && sub.equals("/cancel")) {
                synchronized (LOCK) {
                    if (o.status.equals("PAID")) return new Object[]{409, json("error", "ALREADY_PAID")};
                    o.status = "CANCELLED";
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
                    "cooldownLeftSec", breaker.equals("OPEN") ? (cooldownLeft() + 999) / 1000 : 0)};
            }
            if (method.equals("GET") && path.equals("/api/demo/sms")) {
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
                ORDERS.clear(); SMS.clear(); OUTBOX.clear(); LOGS.clear();
                log("Services reset");
                return new Object[]{200, json("ok", true)};
            }
        }
        return new Object[]{404, json("error", "NOT_FOUND")};
    }

    // ---------------------------------------------------------------- server

    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.setExecutor(Executors.newCachedThreadPool());   // slow payments don't block other requests

        server.createContext("/api/", ex -> {
            try {
                if (ex.getRequestMethod().equals("OPTIONS")) { send(ex, 200, "", "text/plain"); return; }
                String body;
                try (InputStream in = ex.getRequestBody()) { body = new String(in.readAllBytes(), StandardCharsets.UTF_8); }
                Object[] r = route(ex.getRequestMethod(), ex.getRequestURI().getPath(), body,
                    ex.getRequestHeaders().getFirst("X-Network"));
                send(ex, (Integer) r[0], (String) r[1], "application/json");
            } catch (Exception e) {
                send(ex, 500, json("error", "SERVER_ERROR"), "application/json");
            }
        });

        server.createContext("/", ex -> {
            Path page = Path.of("client.html");
            if (!ex.getRequestURI().getPath().equals("/") || !Files.exists(page)) {
                send(ex, 404, "Not found", "text/plain");
                return;
            }
            send(ex, 200, Files.readString(page), "text/html; charset=utf-8");
        });

        Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate(() -> {
            synchronized (LOCK) { gatewayTick(); }
        }, 250, 250, java.util.concurrent.TimeUnit.MILLISECONDS);

        server.start();
        System.out.println("Smart Payment Safety Simulator running on http://localhost:" + port);
        System.out.println("Simulation only: no real payments.");
        System.out.println("Real SMS: " + (RealSender.verifyEnabled() ? "ON (Twilio Verify)" : RealSender.messagesEnabled() ? "ON (Twilio Messages)" : "off")
            + " | Real Telegram: " + (RealSender.telegramEnabled() ? "ON" : "off"));
    }
}
