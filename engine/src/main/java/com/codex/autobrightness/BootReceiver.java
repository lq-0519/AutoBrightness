package com.codex.autobrightness;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 仅处理 Android 正常开机和本应用更新事件，遵守用户主动开启的自启动设置。 */
public final class BootReceiver extends BroadcastReceiver {
    /** 读取后台的持久化配置，记录一次启动判断和系统返回结果。 */
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        if (!boot && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        Settings settings = new Settings(context);
        boolean requested = settings.initialized() && settings.enabled() && settings.autostart();
        Throwable failure = null;
        boolean started = false;
        try {
            if (requested) {
                // 仅车机开机事件结束“暂停至下次启动”，更新应用不改变手动暂停。
                if (boot && settings.pauseUntil() == Long.MAX_VALUE) settings.clearPause();
                BrightnessService.start(context, action);
                started = true;
            }
        } catch (RuntimeException error) { failure = error; }
        finally {
            Log.i("AutoBrightnessLifecycle", VehicleApi.object("event", "boot_receiver", "action", action,
                    "initialized", settings.initialized(), "enabled", settings.enabled(), "autostart", settings.autostart(),
                    "requested", requested, "startAccepted", started,
                    "error", failure == null ? null : failure.toString()).toString());
        }
    }
}
