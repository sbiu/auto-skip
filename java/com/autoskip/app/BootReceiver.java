package com.autoskip.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机/覆盖安装后把常驻守护拉起来，并错峰触发无障碍自愈。 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            if (SkipState.isGuardEnabled(context)) {
                GuardService.start(context);
            }
            A11yKeeper.ensureReadyAsyncDelayed(context, 4500L, true, "boot:" + action);
        }
    }
}
