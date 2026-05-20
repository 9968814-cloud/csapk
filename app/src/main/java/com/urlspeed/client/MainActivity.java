package com.urlspeed.client;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;

public class MainActivity extends Activity {
    EditText apiBaseInput, codeInput;
    TextView logView;
    SharedPreferences sp;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 100);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("地区测速设备端");
        title.setTextSize(22);
        title.setPadding(0,0,0,24);
        root.addView(title);

        TextView tip = new TextView(this);
        tip.setText("后台保活版：启动后通知栏会显示常驻服务。OPPO/vivo/小米等手机还需要在系统设置里允许后台运行/自启动/电池无限制。");
        tip.setPadding(0,0,0,20);
        root.addView(tip);

        TextView t1 = new TextView(this);
        t1.setText("系统地址，例如：https://speed.xxx.com");
        root.addView(t1);
        apiBaseInput = new EditText(this);
        apiBaseInput.setSingleLine(true);
        apiBaseInput.setText(sp.getString("api_base", ""));
        root.addView(apiBaseInput);

        TextView t2 = new TextView(this);
        t2.setText("设备编码，后台设备管理生成");
        t2.setPadding(0,20,0,0);
        root.addView(t2);
        codeInput = new EditText(this);
        codeInput.setSingleLine(true);
        codeInput.setText(sp.getString("device_code", ""));
        root.addView(codeInput);

        Button bindBtn = new Button(this);
        bindBtn.setText("绑定并启动后台常驻服务");
        root.addView(bindBtn);
        Button startBtn = new Button(this);
        startBtn.setText("只启动后台常驻服务");
        root.addView(startBtn);
        Button keepAliveBtn = new Button(this);
        keepAliveBtn.setText("打开后台保活/电池白名单设置");
        root.addView(keepAliveBtn);
        Button appSettingBtn = new Button(this);
        appSettingBtn.setText("打开本应用系统设置");
        root.addView(appSettingBtn);
        Button stopBtn = new Button(this);
        stopBtn.setText("停止服务并通知后台离线");
        root.addView(stopBtn);

        logView = new TextView(this);
        logView.setPadding(0,24,0,0);
        logView.setText("安卓ID：" + getAndroidId() + "\n");
        root.addView(logView);
        setContentView(scroll);

        bindBtn.setOnClickListener(v -> bindAndStart());
        startBtn.setOnClickListener(v -> { saveCfg(); startClientService(); toast("后台常驻服务已启动"); });
        keepAliveBtn.setOnClickListener(v -> openBatteryWhiteList());
        appSettingBtn.setOnClickListener(v -> openAppSettings());
        stopBtn.setOnClickListener(v -> stopClientServiceAndReportOffline());
    }

    void saveCfg() {
        sp.edit()
                .putString("api_base", cleanBase(apiBaseInput.getText().toString()))
                .putString("device_code", codeInput.getText().toString().trim())
                .apply();
    }

    String cleanBase(String s){
        s = s.trim();
        while(s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    String getAndroidId(){ return Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID); }
    void toast(String s){ Toast.makeText(this,s,Toast.LENGTH_SHORT).show(); append(s); }
    void append(String s){ runOnUiThread(() -> logView.append(s + "\n")); }

    void bindAndStart() {
        saveCfg();
        String base = sp.getString("api_base", "");
        String code = sp.getString("device_code", "");
        if (base.isEmpty() || code.isEmpty()) {
            toast("请填写系统地址和设备编码");
            return;
        }
        new Thread(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("device_code", code);
                req.put("android_uid", getAndroidId());
                req.put("android_model", Build.MANUFACTURER + " " + Build.MODEL + " Android" + Build.VERSION.RELEASE);
                JSONObject res = postJson(base + "/api/device/bind.php", req);
                append(res.toString());
                if (res.optBoolean("ok")) {
                    startClientService();
                    append("绑定成功，后台常驻服务已启动");
                    runOnUiThread(this::openBatteryWhiteListIfNeeded);
                }
            } catch (Exception e) {
                append("绑定失败：" + e.getMessage());
            }
        }, "UrlSpeedBindThread").start();
    }

    void startClientService() {
        sp.edit().putBoolean("service_enabled", true).apply();
        Intent it = new Intent(this, DeviceClientService.class);
        it.setAction(DeviceClientService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(it); else startService(it);
    }

    void stopClientServiceAndReportOffline() {
        saveCfg();
        sp.edit().putBoolean("service_enabled", false).apply();
        Intent it = new Intent(this, DeviceClientService.class);
        it.setAction(DeviceClientService.ACTION_STOP);
        try { startService(it); } catch (Exception ignored) { }
        reportOffline();
        toast("服务已停止，正在通知后台离线");
    }

    void openBatteryWhiteListIfNeeded() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                PowerManager pm = (PowerManager)getSystemService(POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    openBatteryWhiteList();
                }
            }
        } catch (Exception ignored) { }
    }

    void openBatteryWhiteList() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                append("请允许忽略电池优化；OPPO/vivo/小米还要手动开启：自启动、后台运行、电池无限制。 ");
                return;
            }
        } catch (Exception e) {
            append("无法直接打开电池白名单：" + e.getMessage());
        }
        openAppSettings();
    }

    void openAppSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            append("打开系统设置失败：" + e.getMessage());
        }
    }

    void reportOffline() {
        String base = sp.getString("api_base", "");
        String code = sp.getString("device_code", "");
        if (base.isEmpty() || code.isEmpty()) {
            append("未填写系统地址或设备编码，无法通知后台离线");
            return;
        }
        new Thread(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("device_code", code);
                req.put("android_uid", getAndroidId());
                JSONObject res = postJson(base + "/api/device/offline.php", req);
                append(res.toString());
            } catch (Exception e) {
                append("通知后台离线失败：" + e.getMessage());
            }
        }, "UrlSpeedOfflineThread").start();
    }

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
}
