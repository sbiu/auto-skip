package com.autoskip.app;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 无障碍权限自愈与保活核心：
 * 1. 优先使用持久权限 WRITE_SECURE_SETTINGS 在进程内直接读写 Settings.Secure（重启或 Shizuku 离线后依然有效）；
 * 2. 若无 WRITE_SECURE_SETTINGS，则通过 Shizuku 写入并顺手执行 pm grant；
 * 3. 自动处理僵尸态/断流态：先移除自身 -> 等 450ms -> 重读最新服务列表并追加自身，强迫系统重新 bindService；
 * 4. 严格保留手机上其他已开启的无障碍服务（如 dailycheckin / autoledger 等），绝不覆盖。
 */
public final class A11yKeeper {
    public static final String SERVICE_FULL = "com.autoskip.app/com.autoskip.app.SkipService";
    public static final String SERVICE_SHORT = "com.autoskip.app/.SkipService";

    private static final long MIN_INTERVAL_MS = 20_000L;
    private static final Object BIND_LOCK = new Object();
    private static final Object HEAL_LOCK = new Object();

    private static volatile long lastHealAttemptElapsed = 0L;
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();

    public interface ResultCallback {
        void onResult(HealResult result);
    }

    public static final class HealResult {
        public final boolean ok;
        public final String channel;
        public final String message;

        HealResult(boolean ok, String channel, String message) {
            this.ok = ok;
            this.channel = channel;
            this.message = message;
        }
    }

    private A11yKeeper() {
    }

    public static void addStateListener(Runnable r) {
        if (r != null) {
            STATE_LISTENERS.addIfAbsent(r);
        }
    }

    public static void removeStateListener(Runnable r) {
        if (r != null) {
            STATE_LISTENERS.remove(r);
        }
    }

    public static void notifyStateChanged() {
        for (Runnable r : STATE_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static void notifyServiceConnected() {
        synchronized (BIND_LOCK) {
            BIND_LOCK.notifyAll();
        }
        notifyStateChanged();
    }

    public static boolean waitForConnected(long timeoutMs) {
        if (SkipService.isConnected()) {
            return true;
        }
        if (timeoutMs <= 0) {
            return false;
        }
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (BIND_LOCK) {
            while (!SkipService.isConnected()) {
                long remain = deadline - SystemClock.elapsedRealtime();
                if (remain <= 0) {
                    break;
                }
                try {
                    BIND_LOCK.wait(Math.min(remain, 500L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return SkipService.isConnected();
    }

    public static boolean hasWriteSecureSettings(Context c) {
        try {
            return c.getApplicationContext().checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean canAutoHeal(Context c) {
        return hasWriteSecureSettings(c) || ShizukuShell.granted();
    }

    public static boolean isAccessibilityMasterEnabled(Context c) {
        try {
            return Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isListedInSettings(Context c) {
        String raw = readEnabledServices(c);
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        for (String part : raw.split(":")) {
            if (isOurComponent(part)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOurComponent(String item) {
        if (item == null) {
            return false;
        }
        String s = item.trim();
        return SERVICE_FULL.equals(s) || SERVICE_SHORT.equals(s);
    }

    private static String readEnabledServices(Context c) {
        try {
            String v = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (v != null) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        if (ShizukuShell.granted()) {
            ShizukuShell.Result r = ShizukuShell.run("settings get secure enabled_accessibility_services", 5000L);
            if (r.ok()) {
                String s = r.output == null ? "" : r.output.trim();
                return "null".equals(s) ? "" : s;
            }
        }
        return "";
    }

    public static void ensureReadyAsync(Context ctx, boolean force, String reason) {
        ensureReadyAsync(ctx, force, false, reason, null);
    }

    public static void ensureReadyAsync(Context ctx, final boolean force, final boolean forceRebind,
                                      final String reason, final ResultCallback cb) {
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        ShizukuShell.EXEC.execute(new Runnable() {
            @Override
            public void run() {
                HealResult hr = ensureReady(app, 4500L, force, forceRebind, reason);
                notifyStateChanged();
                if (cb != null) {
                    try {
                        cb.onResult(hr);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void ensureReadyAsyncDelayed(Context ctx, final long delayMs, final boolean force, final String reason) {
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        ShizukuShell.EXEC.execute(new Runnable() {
            @Override
            public void run() {
                if (delayMs > 0) {
                    sleepQuiet(delayMs);
                }
                ensureReady(app, 4500L, force, false, reason);
                notifyStateChanged();
            }
        });
    }

    public static HealResult ensureReady(Context ctx, long waitTimeoutMs, boolean force, boolean forceRebind, String reason) {
        Context app = ctx.getApplicationContext();
        if (!forceRebind && SkipService.isHealthy()) {
            return new HealResult(true, "already", "无障碍已连接");
        }

        if (!forceRebind && isListedInSettings(app) && isAccessibilityMasterEnabled(app)) {
            if (waitForConnected(2500L)) {
                return new HealResult(true, "system-bind", "系统自动绑定成功");
            }
        }

        long now = SystemClock.elapsedRealtime();
        if (!force && now - lastHealAttemptElapsed < MIN_INTERVAL_MS) {
            return new HealResult(false, "throttled", "冷却时间内跳过重复自愈");
        }

        synchronized (HEAL_LOCK) {
            if (!forceRebind && SkipService.isHealthy()) {
                return new HealResult(true, "already", "无障碍已连接");
            }
            now = SystemClock.elapsedRealtime();
            if (!force && now - lastHealAttemptElapsed < MIN_INTERVAL_MS) {
                return new HealResult(false, "throttled", "冷却时间内跳过重复自愈");
            }
            lastHealAttemptElapsed = now;

            boolean hasPerm = hasWriteSecureSettings(app);
            if (!hasPerm) {
                ShizukuShell.awaitBinder(1500L);
                if (ShizukuShell.granted()) {
                    ShizukuShell.grantPermanentPermissions(app);
                    hasPerm = hasWriteSecureSettings(app);
                }
            }

            String currentRaw = readEnabledServices(app);
            Set<String> others = new LinkedHashSet<>();
            boolean hadOurs = false;
            parseServices(currentRaw, others);
            hadOurs = containsOurs(currentRaw);

            String withoutOurs = joinColon(others);
            String withOurs = withoutOurs.isEmpty() ? SERVICE_FULL : (withoutOurs + ":" + SERVICE_FULL);

            if (hadOurs || forceRebind) {
                String chOff = writeServices(app, withoutOurs, false);
                if (chOff == null) {
                    return new HealResult(false, "none", "缺少 WRITE_SECURE_SETTINGS 且 Shizuku 未授权");
                }
                sleepQuiet(450L);
                // 450ms 后重读最新列表，避免并发自愈覆盖其他 App 的无障碍服务
                String latestRaw = readEnabledServices(app);
                Set<String> latestOthers = new LinkedHashSet<>();
                parseServices(latestRaw, latestOthers);
                String latestWithout = joinColon(latestOthers);
                withOurs = latestWithout.isEmpty() ? SERVICE_FULL : (latestWithout + ":" + SERVICE_FULL);
            }

            String channel = writeServices(app, withOurs, true);
            if (channel == null) {
                return new HealResult(false, "none", "缺少 WRITE_SECURE_SETTINGS 且 Shizuku 未授权");
            }

            if (waitForConnected(waitTimeoutMs)) {
                SkipService.setProbeBroken(false);
                return new HealResult(true, channel, "已通过 " + channel + " 自动开启并绑定无障碍");
            }

            if (isListedInSettings(app)) {
                return new HealResult(false, channel, "已写入无障碍设置，等待系统绑定（如小米受限设置未放行需允许一次）");
            }
            return new HealResult(false, channel, "通过 " + channel + " 写入无障碍设置失败");
        }
    }

    private static void parseServices(String raw, Set<String> others) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        for (String part : raw.split(":")) {
            String s = part.trim();
            if (s.isEmpty() || "null".equals(s)) {
                continue;
            }
            if (!isOurComponent(s)) {
                others.add(s);
            }
        }
    }

    private static boolean containsOurs(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        for (String part : raw.split(":")) {
            if (isOurComponent(part)) {
                return true;
            }
        }
        return false;
    }

    private static String writeServices(Context app, String servicesValue, boolean enableMaster) {
        if (hasWriteSecureSettings(app)) {
            try {
                boolean ok1 = Settings.Secure.putString(
                        app.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        servicesValue);
                boolean ok2 = !enableMaster || Settings.Secure.putInt(
                        app.getContentResolver(),
                        Settings.Secure.ACCESSIBILITY_ENABLED,
                        1);
                if (ok1 && ok2) {
                    String readback = Settings.Secure.getString(
                            app.getContentResolver(),
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                    String expected = servicesValue == null ? "" : servicesValue;
                    String actual = readback == null ? "" : readback;
                    if (expected.equals(actual)) {
                        return "WRITE_SECURE_SETTINGS";
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        ShizukuShell.awaitBinder(1500L);
        if (!ShizukuShell.granted()) {
            return null;
        }
        String quoted = shellQuote(servicesValue == null ? "" : servicesValue);
        ShizukuShell.Result r1 = ShizukuShell.run(
                "settings put secure enabled_accessibility_services " + quoted, 6000L);
        if (!r1.ok()) {
            return null;
        }
        if (enableMaster) {
            ShizukuShell.Result r2 = ShizukuShell.run("settings put secure accessibility_enabled 1", 6000L);
            if (!r2.ok()) {
                return null;
            }
        }
        return "Shizuku";
    }

    private static String joinColon(Set<String> items) {
        List<String> list = new ArrayList<>(items);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
