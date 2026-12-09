package com.autoskip.app;

import android.app.Application;

/**
 * Application 入口：加载开关状态、初始化 Shizuku 监听，并在守护开启时异步确保无障碍就绪。
 */
public class AutoSkipApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        SkipState.load(this);
        ShizukuShell.init(this);
        if (SkipState.isGuardEnabled(this)) {
            A11yKeeper.ensureReadyAsyncDelayed(this, 1200L, false, "app-start");
        }
    }
}
