package com.urlspeed.client;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

public class DeviceClientService extends Service {
    public static final String ACTION_START = "com.urlspeed.client.action.START";
    public static final String ACTION_STOP = "com.urlspeed.client.action.STOP";

    private static final int NOTIFICATION_ID = 7701;
    private static final String CHANNEL_ID = "speed_client_keep_alive";
    private static final String BROWSER_UA = "Mozilla/5.0 (Linux; Android 10; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    private static volatile SSLSocketFactory trustAllSslFactory;
    private static final HostnameVerifier TRUST_ALL_HOSTNAME = new HostnameVerifier() {
        @Override public boolean verify(String hostname, SSLSession session) { return true; }
    };

    volatile boolean running = false;
    volatile boolean explicitStop = false;
    Thread worker;
    int pollMs = 1500;
    PowerManager.WakeLock wakeLock;

    @Override public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIFICATION_ID, notification("设备测速服务运行中，切到后台也会继续测速"));
        acquireWakeLock();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();

        if (ACTION_STOP.equals(action)) {
            explicitStop = true;
            running = false;
            getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("service_enabled", false).apply();
            if (worker != null) {
                try { worker.interrupt(); } catch (Exception ignored) { }
            }
            reportOfflineAsync();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }

        explicitStop = false;
        getSharedPreferences("cfg", MODE_PRIVATE).edit().putBoolean("service_enabled", true).apply();
        ensureWorker();
        return START_STICKY;
    }

    private synchronized void ensureWorker() {
        if (running && worker != null && worker.isAlive()) return;
        running = true;
        worker = new Thread(this::loop, "UrlSpeedClientWorker");
        worker.setDaemon(false);
        worker.start();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // 用户回到桌面/划掉最近任务时，不主动上报离线；继续让前台服务保活。
        // 部分国产系统会杀服务，这里做一次延迟自启。
        if (!explicitStop) scheduleRestart(3000);
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        running = false;
        if (worker != null) {
            try { worker.interrupt(); } catch (Exception ignored) { }
        }
        releaseWakeLock();
        // 只有用户点“停止服务”才通知后台离线；系统杀进程/切后台不主动离线。
        if (explicitStop) {
            reportOfflineAsync();
        } else {
            scheduleRestart(3000);
        }
        super.onDestroy();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "测速设备常驻服务", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("保持设备在线并接收测速任务");
            ch.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
            NotificationManager nm = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    Notification notification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        int piFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 100, openIntent, piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("地区测速设备端")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentIntent(pi)
                .setOngoing(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis());
        if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
        return b.build();
    }

    void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager)getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UrlSpeedClient:KeepAlive");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception ignored) { }
    }

    void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) { }
    }

    void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Exception ignored) { }
    }

    void scheduleRestart(long delayMs) {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            if (!sp.getBoolean("service_enabled", false)) return;
            String base = sp.getString("api_base", "");
            String code = sp.getString("device_code", "");
            if (base.isEmpty() || code.isEmpty()) return;

            Intent restart = new Intent(getApplicationContext(), DeviceClientService.class);
            restart.setAction(ACTION_START);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getService(getApplicationContext(), 7702, restart, flags);
            AlarmManager am = (AlarmManager)getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long triggerAt = System.currentTimeMillis() + delayMs;
            if (Build.VERSION.SDK_INT >= 23) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
            else am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi);
        } catch (Exception ignored) { }
    }

    void loop() {
        while (running) {
            try {
                SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
                String base = sp.getString("api_base", "");
                String code = sp.getString("device_code", "");
                if (base.isEmpty() || code.isEmpty()) {
                    sleep(3000);
                    continue;
                }

                JSONObject common = new JSONObject();
                common.put("device_code", code);
                common.put("android_uid", androidId());

                JSONObject res = postJson(base + "/api/device/fetch.php", common);
                pollMs = Math.max(800, res.optInt("poll_interval_ms", pollMs));

                if (res.optBoolean("ok") && res.optBoolean("has_job")) {
                    JSONObject job = res.getJSONObject("job");
                    TestResult tr = testUrl(job.optString("url"), job.optString("scheme"), job.optInt("timeout_ms", 6000));

                    JSONObject report = new JSONObject();
                    report.put("device_code", code);
                    report.put("android_uid", androidId());
                    report.put("task_device_id", job.optLong("task_device_id"));
                    report.put("ok", tr.ok);
                    report.put("http_code", tr.httpCode);
                    report.put("connect_ms", tr.connectMs);
                    report.put("total_ms", tr.totalMs);
                    report.put("final_url", tr.finalUrl);
                    report.put("message", tr.message);
                    postJson(base + "/api/device/report.php", report);
                }
            } catch (Exception ignored) { }

            if (running) sleep(pollMs);
        }
    }

    void reportOfflineAsync() {
        try {
            SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
            String base = sp.getString("api_base", "");
            String code = sp.getString("device_code", "");
            if (base.isEmpty() || code.isEmpty()) return;

            JSONObject req = new JSONObject();
            req.put("device_code", code);
            req.put("android_uid", androidId());

            new Thread(() -> {
                try { postJson(base + "/api/device/offline.php", req); } catch (Exception ignored) { }
            }, "UrlSpeedClientOfflineReport").start();
        } catch (Exception ignored) { }
    }

    String androidId(){ return Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID); }
    void sleep(long ms){ try{Thread.sleep(ms);}catch(Exception ignored){} }

    static JSONObject postJson(String url, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestMethod("POST");
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setDoOutput(true);
        try(OutputStream os = c.getOutputStream()){
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        String text;
        try(Scanner sc = new Scanner(c.getInputStream(), "UTF-8").useDelimiter("\\A")){
            text = sc.hasNext() ? sc.next() : "{}";
        }
        return new JSONObject(text);
    }

    TestResult testUrl(String raw, String scheme, int timeoutMs) {
        if (raw == null) raw = "";
        raw = raw.trim();
        if (raw.startsWith("https://")) return doTestWithHttpsCompat(raw, timeoutMs);
        if (raw.startsWith("http://")) return doTest(raw, timeoutMs);
        if ("https".equals(scheme)) return doTestWithHttpsCompat("https://" + raw, timeoutMs);
        if ("http".equals(scheme)) return doTest("http://" + raw, timeoutMs);

        TestResult https = doTest("https://" + raw, timeoutMs);
        if (https.ok) return https;

        // 有些站手机浏览器能打开，但普通 HttpURLConnection 因证书链/主机名/TLS 兼容问题会报 SSLHandshakeException。
        // 这里增加一次 HTTPS 兼容测速重试，让结果更接近手机浏览器访问情况。
        TestResult httpsCompat = null;
        if (isSslProblem(https.message)) {
            httpsCompat = doTestCompatSsl("https://" + raw, timeoutMs);
            if (httpsCompat.ok) return httpsCompat;
        }

        TestResult http = doTest("http://" + raw, timeoutMs);
        if (http.ok) return http;

        if (httpsCompat != null) {
            http.message = "HTTPS失败：" + https.message + "；HTTPS兼容失败：" + httpsCompat.message + "；HTTP失败：" + http.message;
        } else {
            http.message = "HTTPS失败：" + https.message + "；HTTP失败：" + http.message;
        }
        return http;
    }

    TestResult doTestWithHttpsCompat(String url, int timeoutMs) {
        TestResult strict = doTest(url, timeoutMs);
        if (strict.ok) return strict;
        if (isSslProblem(strict.message)) {
            TestResult compat = doTestCompatSsl(url, timeoutMs);
            if (compat.ok) return compat;
            compat.message = "HTTPS失败：" + strict.message + "；HTTPS兼容失败：" + compat.message;
            return compat;
        }
        return strict;
    }

    boolean isSslProblem(String msg) {
        if (msg == null) return false;
        return msg.contains("SSL") || msg.contains("CertPath") || msg.contains("certificate") || msg.contains("hostname");
    }

    TestResult doTest(String url, int timeoutMs) {
        return doTestInternal(url, timeoutMs, false);
    }

    TestResult doTestCompatSsl(String url, int timeoutMs) {
        TestResult r = doTestInternal(url, timeoutMs, true);
        if (r.ok) r.message = "访问正常（HTTPS兼容模式）";
        return r;
    }

    TestResult doTestInternal(String url, int timeoutMs, boolean looseSsl) {
        TestResult r = new TestResult();
        r.finalUrl = url;
        long start = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            long connectStart = System.currentTimeMillis();
            c = openConnection(url, timeoutMs, looseSsl);
            c.connect();
            r.connectMs = (int)(System.currentTimeMillis() - connectStart);
            r.httpCode = c.getResponseCode();
            r.finalUrl = c.getURL().toString();
            r.ok = r.httpCode >= 200 && r.httpCode < 400;
            r.message = r.ok ? "访问正常" : ("HTTP状态异常：" + r.httpCode);
        } catch (Exception e) {
            r.ok = false;
            r.message = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            r.totalMs = (int)(System.currentTimeMillis() - start);
            if (c != null) c.disconnect();
        }
        return r;
    }

    HttpURLConnection openConnection(String url, int timeoutMs, boolean looseSsl) throws Exception {
        HttpURLConnection c = (HttpURLConnection)new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setUseCaches(false);
        c.setDefaultUseCaches(false);
        c.setConnectTimeout(timeoutMs);
        c.setReadTimeout(timeoutMs);
        c.setRequestMethod("GET");
        c.setRequestProperty("User-Agent", BROWSER_UA);
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8");
        c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        c.setRequestProperty("Connection", "close");
        c.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0, must-revalidate");
        c.setRequestProperty("Pragma", "no-cache");
        c.setRequestProperty("Expires", "0");

        if (looseSsl && c instanceof HttpsURLConnection) {
            HttpsURLConnection hc = (HttpsURLConnection)c;
            hc.setSSLSocketFactory(getTrustAllSslFactory());
            hc.setHostnameVerifier(TRUST_ALL_HOSTNAME);
        }
        return c;
    }

    static SSLSocketFactory getTrustAllSslFactory() throws Exception {
        if (trustAllSslFactory != null) return trustAllSslFactory;
        synchronized (DeviceClientService.class) {
            if (trustAllSslFactory != null) return trustAllSslFactory;
            TrustManager[] trustAll = new TrustManager[]{ new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }};
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            trustAllSslFactory = sc.getSocketFactory();
            return trustAllSslFactory;
        }
    }

    static class TestResult {
        boolean ok;
        int httpCode;
        int connectMs;
        int totalMs;
        String finalUrl = "";
        String message = "";
    }
}
