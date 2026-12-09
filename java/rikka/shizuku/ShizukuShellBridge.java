package rikka.shizuku;

import android.os.Build;

import java.util.concurrent.TimeUnit;

import moe.shizuku.server.IRemoteProcess;

/**
 * 放在 rikka.shizuku 包中调用 ShizukuRemoteProcess 的包内构造器与 waitForTimeout，防止远程命令挂起。
 */
public final class ShizukuShellBridge {
    private ShizukuShellBridge() {
    }

    public static Process wrap(IRemoteProcess remote) {
        return new ShizukuRemoteProcess(remote);
    }

    public static boolean waitForTimeout(Process p, long timeoutMs) throws InterruptedException {
        if (p instanceof ShizukuRemoteProcess) {
            return ((ShizukuRemoteProcess) p).waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS);
        }
        if (Build.VERSION.SDK_INT >= 26) {
            return p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
        }
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (true) {
            try {
                p.exitValue();
                return true;
            } catch (IllegalThreadStateException e) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0L) {
                    return false;
                }
                Thread.sleep(Math.min(50L, remain));
            }
        }
    }
}
