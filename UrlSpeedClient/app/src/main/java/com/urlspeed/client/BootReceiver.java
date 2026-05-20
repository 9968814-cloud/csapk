package com.urlspeed.client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;

        SharedPreferences sp = context.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        boolean enabled = sp.getBoolean("service_enabled", false);
        String base = sp.getString("api_base", "");
        String code = sp.getString("device_code", "");
        if (!enabled || base.isEmpty() || code.isEmpty()) return;

        Intent service = new Intent(context, DeviceClientService.class);
        service.setAction(DeviceClientService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(service); else context.startService(service);
    }
}
