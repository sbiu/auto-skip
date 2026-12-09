package com.autoskip.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuShellBridge;

/**
 * Shizuku 桥接与永久无障碍/保活权限授予器（不涉及任何网络权限）：
 * 1. 获得 Shizuku 授权后自动授予 WRITE_SECURE_SETTINGS、电池白名单、后台运行及 MIUI 自启动/后台弹出；
 * 2. 随后自动开启/重绑 SkipService，此后即使重启或 Shizuku 离线也能通过 WRITE_SECURE_SETTINGS 自动自愈。
 */
public final class ShizukuShell {
    public static final int REQ_CODE = 6161;
    public static final long DEFAULT_TIMEOUT_MS = 8000L;
    private static final int MAX_OUTPUT_BYTES = 65536;

    public static final ExecutorService EXEC = Executors.newFixedThreadPool(2, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "autoskip-shizuku");
            t.setDaemon(true);
            return t;
        }
    });

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean GRANTING = new AtomicBoolean(false);
    private static volatile CountDownLatch binderLatch = new CountDownLatch(1);
    private static volatile Context appCtx;
    private static volatile String lastGrantSummary = "";
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();

    private ShizukuShell() {
    }

    public static void init(Context ctx) {
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        }
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        try {
            Shizuku.addBinderReceivedListenerSticky(new Shizuku.OnBinderReceivedListener() {
                @Override
                public void onBinderReceived() {
                    binderLatch.countDown();
                    final Context c = appCtx;
                    notifyListeners();
                    if (c != null && granted()) {
                        EXEC.execute(new Runnable() {
                            @Override
                            public void run() {
                                ensurePermanentGrantsAndA11y(c, "binder-received");
                                notifyListeners();
                            }
                        });
                    }
                }
            });
            Shizuku.addBinderDeadListener(new Shizuku.OnBinderDeadListener() {
                @Override
                public void onBinderDead() {
                    binderLatch = new CountDownLatch(1);
                    notifyListeners();
                }
            });
            Shizuku.addRequestPermissionResultListener(new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    final Context c = appCtx;
                    boolean ok = grantResult == PackageManager.PERMISSION_GRANTED;
                    notifyListeners();
                    if (ok && c != null) {
                        EXEC.execute(new Runnable() {
                            @Override
                            public void run() {
                                grantPermanentPermissions(c);
                                A11yKeeper.ensureReady(c, 4500L, true, false, "shizuku-grant");
                                notifyListeners();
                            }
                        });
                    }
                }
            });
        } catch (Throwable ignored) {
        }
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

    public static void notifyListeners() {
        for (Runnable r : STATE_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static boolean running() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean granted() {
        try {
            if (!Shizuku.pingBinder()) {
                return false;
            }
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean awaitBinder(long timeoutMs) {
        if (running()) {
            return true;
        }
        if (timeoutMs <= 0) {
            return false;
        }
        try {
            binderLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return running();
    }

    public static void requestPermission() {
        try {
            Shizuku.requestPermission(REQ_CODE);
        } catch (Throwable ignored) {
        }
    }

    public static String getLastGrantSummary() {
        return lastGrantSummary;
    }

    public static void ensurePermanentGrantsAndA11y(Context ctx, String reason) {
        if (ctx == null || !granted()) {
            return;
        }
        Context app = ctx.getApplicationContext();
        if (!A11yKeeper.hasWriteSecureSettings(app)) {
            grantPermanentPermissions(app);
        }
        if (!SkipService.isHealthy()) {
            A11yKeeper.ensureReady(app, 4500L, true, SkipService.isProbeBroken(), reason);
        }
    }

    public static String grantPermanentPermissions(Context ctx) {
        if (ctx == null || !granted()) {
            return "Shizuku 未授权，无法自动配置";
        }
        if (!GRANTING.compareAndSet(false, true)) {
            return "正在执行授权...";
        }
        try {
            Context app = ctx.getApplicationContext();
            String pkg = app.getPackageName();
            String[][] cmds = {
                    {"WRITE_SECURE_SETTINGS", "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS"},
                    {"电池白名单", "dumpsys deviceidle whitelist +" + pkg},
                    {"后台运行", "cmd appops set " + pkg + " RUN_IN_BACKGROUND allow"},
                    {"无限制后台", "cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow"},
                    {"MIUI 自启动", "cmd appops set " + pkg + " 10008 allow"},
                    {"MIUI 后台弹出", "cmd appops set " + pkg + " 10021 allow"}
            };
            StringBuilder sb = new StringBuilder();
            for (String[] item : cmds) {
                Result r = run(item[1], 6000L);
                String out = r.output == null ? "" : r.output.trim().replace('\n', ' ');
                sb.append(item[0]).append(": ")
                        .append(r.ok() ? "OK" : ("exit=" + r.code + (out.isEmpty() ? "" : " " + out)))
                        .append('\n');
            }
            lastGrantSummary = sb.toString().trim();
            return lastGrantSummary;
        } finally {
            GRANTING.set(false);
        }
    }

    public static Result run(String cmd, long timeoutMs) {
        Result r = new Result();
        if (!granted()) {
            r.code = -1;
            r.output = "shizuku-not-granted";
            return r;
        }
        Process p = null;
        try {
            String[] env = {"PATH=/system/bin:/system/xbin:/sbin"};
            IBinder binder = Shizuku.getBinder();
            if (binder == null) {
                r.code = -1;
                r.output = "shizuku-binder-null";
                return r;
            }
            IShizukuService svc = IShizukuService.Stub.asInterface(binder);
            String wrapped = "( " + cmd + " ) 2>&1";
            IRemoteProcess rp = svc.newProcess(new String[]{"sh", "-c", wrapped}, env, null);
            p = ShizukuShellBridge.wrap(rp);
            final Process proc = p;
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            Thread reader = new Thread(new Runnable() {
                @Override
                public void run() {
                    drainBounded(proc.getInputStream(), out);
                }
            }, "shizuku-read");
            reader.setDaemon(true);
            reader.start();

            boolean finished = ShizukuShellBridge.waitForTimeout(proc, Math.max(1000L, timeoutMs));
            if (!finished) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
                r.code = -3;
                r.output = "timeout after " + timeoutMs + "ms";
                return r;
            }
            try {
                reader.join(500L);
            } catch (InterruptedException ignored) {
            }
            r.code = proc.exitValue();
            r.output = out.toString("UTF-8");
        } catch (Throwable t) {
            r.code = -2;
            r.output = t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
        return r;
    }

    private static void drainBounded(InputStream in, ByteArrayOutputStream out) {
        if (in == null) {
            return;
        }
        byte[] buf = new byte[1024];
        int total = 0;
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (total < MAX_OUTPUT_BYTES) {
                    int keep = Math.min(n, MAX_OUTPUT_BYTES - total);
                    out.write(buf, 0, keep);
                    total += keep;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static final class Result {
        public int code;
        public String output = "";

        public boolean ok() {
            return code == 0;
        }
    }
}
