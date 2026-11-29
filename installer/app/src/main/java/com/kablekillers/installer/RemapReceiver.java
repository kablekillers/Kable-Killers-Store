package com.kablekillers.installer;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * Receives remote-button settings from the phone over ADB:
 *   am broadcast -n com.kablekillers.installer/.RemapReceiver --es map "191:com.kablekillers.tv;..."
 *   am broadcast -n com.kablekillers.installer/.RemapReceiver --es cmd learn
 * Protected by the DUMP permission, which the ADB shell has and normal apps can't get.
 */
public class RemapReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        SharedPreferences p = ctx.getSharedPreferences(RemapService.PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = p.edit();
        if ("learn".equals(intent.getStringExtra("cmd"))) ed.putBoolean("learn", true);
        if ("cancel".equals(intent.getStringExtra("cmd"))) ed.putBoolean("learn", false);
        String map = intent.getStringExtra("map");
        if (map != null) {
            for (String k : p.getAll().keySet()) if (k.startsWith("k") || k.startsWith("r")) ed.remove(k);
            for (String pair : map.split(";")) {
                int c = pair.indexOf(':');
                if (c <= 0) continue;
                if (pair.startsWith("@")) { // "@com.netflix.ninja:com.kablekillers.tv" = app-button redirect
                    String from = pair.substring(1, c).trim(), to = pair.substring(c + 1).trim();
                    if (!from.isEmpty() && !to.isEmpty()) ed.putString("r" + from, to);
                    continue;
                }
                try {
                    int code = Integer.parseInt(pair.substring(0, c).trim());
                    String pkg = pair.substring(c + 1).trim();
                    if (!pkg.isEmpty()) ed.putString("k" + code, pkg);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        ed.apply();
        Log.i(RemapService.TAG, "CONFIG OK");
    }
}
