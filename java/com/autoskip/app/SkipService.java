package com.autoskip.app;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 开屏广告跳过服务（v1.3+，前台会话模型 + 延迟加载脉冲补扫 + 点击回查兜底）。
 *
 * 行为契约：
 *  - 监听窗口状态变化 / 窗口内容变化 / 窗口列表变化；
 *  - 只在“应用进入前台”后的 15 秒会话内工作，其余时间回到事件回调直接 return；
 *  - 启动前 8 秒内执行轻量脉冲补扫，覆盖桌面退场动画后延迟渲染出的开屏广告；
 *  - ACTION_CLICK 后 240ms 自动回查，若广告 SDK 拦截了无坐标点击则自动降级为手势坐标点击；
 *  - 一次会话最多记 1 次跳过（避免广告关闭后的界面切换重复计数/误点）。
 */
public class SkipService extends AccessibilityService {

    private static final String TAG = "AutoSkip";
    private static final String PREFS = "auto_skip";
    private static final String KEY_COUNT = "skip_count";
    private static final String KEY_LAST = "last_package";

    static final String ACTION_STATE_CHANGED = "com.autoskip.app.STATE_CHANGED";

    /** 进入前台后最多工作 15 秒。 */
    private static final long SESSION_WINDOW_MS = 15_000L;
    /** 启动期脉冲补扫窗口：覆盖冷启动及桌面退场动画后 1~10 秒才渲染出开屏广告或悬浮窗的应用（知乎/微博/B站/脉脉等）。 */
    private static final long PULSE_WINDOW_MS = 10_000L;
    private static final long PULSE_INTERVAL_MS = 280L;
    /** 距上一条“应用事件”超过这个时间，视为一次新的前台会话（切出过/回后台/热启动）。 */
    private static final long SESSION_GAP_MS = 1_200L;
    private static final long MIN_SCAN_INTERVAL_MS = 110L;
    private static final long MIN_SETTLE_MS = 100L;
    /** 首帧内容事件可能比带 Activity 类名的 WINDOW_STATE_CHANGED 早到（HyperOS 动画期可达 ~600ms），未拿到类名时短暂退让，避免误触小程序内页面。 */
    private static final long WAIT_ACTIVITY_CLASS_MS = 700L;
    private static final long FIRST_DELAYED_SCAN_MS = 240L;
    private static final int MAX_SCANS = 100;
    private static final int MAX_GESTURE_ATTEMPTS = 4;
    private static final int MAX_POPUP_GESTURE_ATTEMPTS = 2;
    private static final long GESTURE_RETRY_MS = 360L;
    /** ACTION_CLICK 后的回查间隔：若广告仍在屏则自动降级为手势坐标点击。 */
    private static final long ACTION_VERIFY_MS = 240L;
    private static final long CLICK_COOLDOWN_MS = 260L;
    private static final String PKG_MAIMAI = "com.taou.maimai";
    private static final boolean DEBUG = false;

    /** 最近一次成功跳过的信息（GuardService 的「误跳？屏蔽」用）。 */
    static volatile String lastSkipPkg;
    static volatile String lastSkipClass;
    static volatile String lastSkipLabel;
    static volatile long lastSkipAt;

    /** 无障碍服务当前是否已连接（GuardService 看门狗用）。 */
    private static volatile boolean connected;
    /** 最近一次服务连上的时间（elapsedRealtime），用于看门狗启动宽限期。 */
    static volatile long connectedAt;
    /** 连续探活失败标记：绑定在但系统不再派发事件/不返回窗口（如 Crashed services 僵尸态）。 */
    private static volatile boolean probeBroken;
    /** 最近一条无障碍事件的时间（elapsedRealtime），用于诊断与探活。 */
    static volatile long lastEventAt;

    private static volatile SkipService instance;

    static boolean isConnected() {
        return connected && instance != null;
    }

    static boolean isProbeBroken() {
        return probeBroken;
    }

    static void setProbeBroken(boolean broken) {
        probeBroken = broken;
    }

    static boolean isHealthy() {
        return isConnected() && !probeBroken;
    }

    /** 温和刷新服务订阅配置（不杀进程，避免触发系统的 Crashed services 僵尸断流）。 */
    static void reapplyServiceInfo() {
        SkipService s = instance;
        if (s != null && connected) {
            s.applyEnabled();
        }
    }

    /**
     * 给 GuardService 探活：判断无障碍 IPC 是否仍畅通。
     * 不要求根节点必须有子节点（游戏/播放器/纯画布或切换瞬间可能为 0 子节点），
     * 只要近期刚收到无障碍事件、拿到非空根节点、或 getWindows() 非空即视为存活。
     */
    static boolean probeAlive() {
        SkipService s = instance;
        if (s == null || !connected) {
            return false;
        }
        long last = lastEventAt;
        if (last > 0 && SystemClock.elapsedRealtime() - last < 90_000L) {
            return true;
        }
        try {
            if (s.getRootInActiveWindow() != null) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            List<AccessibilityWindowInfo> windows = s.getWindows();
            if (windows != null && !windows.isEmpty()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isValidRoot(AccessibilityNodeInfo root) {
        return root != null && root.getChildCount() > 0;
    }

    private static final int CLICK_NONE = 0;
    private static final int CLICK_GESTURE = 1;
    private static final int CLICK_ACTION = 2;

    /** 诊断信息全内存化，避免每次无障碍事件写 SharedPreferences 磁盘。 */
    private static final AtomicInteger debugEventCount = new AtomicInteger(0);
    private static volatile String debugLastEvent = "-";
    private static volatile String debugSnapshot = "";

    static int getDebugEventCount(Context context) {
        int cur = debugEventCount.get();
        if (cur == 0 && context != null) {
            try {
                int saved = context.getSharedPreferences(PREFS, MODE_PRIVATE).getInt("dbg_events", 0);
                if (saved > 0) {
                    debugEventCount.compareAndSet(0, saved);
                    return debugEventCount.get();
                }
            } catch (Throwable ignored) {
            }
        }
        return cur;
    }

    static String getDebugLastEvent(Context context) {
        String s = debugLastEvent;
        if ("-".equals(s) && context != null) {
            try {
                String saved = context.getSharedPreferences(PREFS, MODE_PRIVATE).getString("dbg_last", "-");
                if (saved != null && !saved.isEmpty()) {
                    return saved;
                }
            } catch (Throwable ignored) {
            }
        }
        return s;
    }

    static String getDebugSnapshot(Context context) {
        String s = debugSnapshot;
        if ((s == null || s.isEmpty()) && context != null) {
            try {
                String saved = context.getSharedPreferences(PREFS, MODE_PRIVATE).getString("dbg_tree", "");
                if (saved != null && !saved.isEmpty()) {
                    return saved;
                }
            } catch (Throwable ignored) {
            }
        }
        return s == null ? "" : s;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> imePackages = new HashSet<>();

    // ---- 前台会话状态 ----
    private String foregroundPackage;
    private String foregroundClass;
    private String inheritedClass;
    private String lastHitLabel;
    private long sessionStartedAt;
    private long lastAppEventAt;
    private long lastScanAt;
    private long lastActionClickAt;
    private int scanCount;
    private int sessionIndex;
    private int actionAttempts;
    private int gestureAttempts;
    private int popupActionAttempts;
    private int popupGestureAttempts;
    private boolean pendingTargetIsPopup;
    private boolean recorded;
    private boolean splashSkippedThisSession;
    private boolean popupClosedThisSession;
    private AccessibilityNodeInfo lastEventSourceRoot;
    private int snapshotNodeCount;
    private boolean receiverRegistered;
    private boolean screenOffReceiverRegistered;
    private boolean leftAppSinceEvent;
    private boolean pulseActive;

    private int screenWidth;
    private int screenHeight;
    private String homePackage;
    private PowerManager powerManager;

    private final Runnable delayedScan = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            String rawActivePkg = getRawActiveWindowPackage();
            if (getPackageName().equals(rawActivePkg)) {
                if ((actionAttempts > 0 || gestureAttempts > 0
                        || popupActionAttempts > 0 || popupGestureAttempts > 0)
                        && foregroundPackage != null) {
                    recordOnce(foregroundPackage);
                }
                endSession();
                return;
            }
            // 自愈校验：仅当屏幕真实活动应用已切换为另一个非忽略应用时才纠正会话；
            // 桌面启动/近期任务动画期间 activeWindow 可能仍短暂报告为 com.miui.home，绝不因此 endSession() 误杀刚开启的扫描会话
            String activeAppPkg = (rawActivePkg != null && !isIgnoredPackage(rawActivePkg)) ? rawActivePkg : null;
            if (activeAppPkg != null && !activeAppPkg.equals(foregroundPackage)) {
                startSession(activeAppPkg, now, true, false);
            }
            scanInternal(now, null);
            if (foregroundPackage != null && !isSessionCompleted() && pulseActive
                    && now - sessionStartedAt < PULSE_WINDOW_MS) {
                handler.removeCallbacks(this);
                handler.postDelayed(this, PULSE_INTERVAL_MS);
            }
        }
    };

    /** 主界面的开关通过广播通知服务即时启停，避免轮询。 */
    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (SkipRules.ACTION_RULES_CHANGED.equals(intent.getAction())) {
                SkipRules.load(SkipService.this);
                return;
            }
            SkipState.load(SkipService.this);
            applyEnabled();
            if (!SkipState.isEnabled()) {
                endSession();
            }
        }
    };

    /**
     * 服务刚连上时的自愈：系统可能在上一次会话里解绑过服务，
     * 此时开屏广告已经显示、错过了会话开始的那个事件。这里对当前前台窗口补一次会话。
     */
    private final Runnable healOnConnect = new Runnable() {
        @Override
        public void run() {
            if (!SkipState.isEnabled()) {
                return;
            }
            try {
                String pkg = getActiveAppPackage();
                if (pkg == null || pkg.isEmpty() || isIgnoredPackage(pkg)) {
                    return;
                }
                startSession(pkg, SystemClock.uptimeMillis(), true, false);
                if (DEBUG) {
                    Log.i(TAG, "heal session " + pkg);
                }
            } catch (Throwable ignored) {
            }
        }
    };

    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            leftAppSinceEvent = true;
            pulseActive = false;
            handler.removeCallbacks(delayedScan);
        }
    };

    /** 诊断计数：纯内存自增，500ms 内不拼接字符串、零磁盘写入。 */
    private long lastDebugAt;

    private void debug(String pkg, int eventType) {
        debugEventCount.incrementAndGet();
        long now = SystemClock.uptimeMillis();
        if (now - lastDebugAt > 500) {
            lastDebugAt = now;
            debugLastEvent = pkg + "/" + eventType;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        updateScreenSize();
        refreshImePackages();
        try {
            int savedEvents = getSharedPreferences(PREFS, MODE_PRIVATE).getInt("dbg_events", 0);
            if (savedEvents > 0) {
                debugEventCount.compareAndSet(0, savedEvents);
            }
        } catch (Throwable ignored) {
        }
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(home, 0);
            if (ri != null && ri.activityInfo != null) {
                homePackage = ri.activityInfo.packageName;
            }
        } catch (Throwable ignored) {
            homePackage = null;
        }
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("home_pkg", homePackage == null ? "-" : homePackage).apply();
        } catch (Throwable ignored) {
        }
        SkipState.load(this);
        SkipRules.load(this);
        registerStateReceiver();
        registerScreenOffReceiver();
        connected = true;
        instance = this;
        connectedAt = SystemClock.elapsedRealtime();
        probeBroken = false;
        A11yKeeper.notifyServiceConnected();
        applyEnabled();
        handler.postDelayed(healOnConnect, 350);
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putLong("last_connect", System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
        }
        if (SkipState.isGuardEnabled(this)) {
            GuardService.start(this);
        }
        Log.i(TAG, "service connected, home=" + homePackage + " enabled=" + SkipState.isEnabled());
    }

    private void registerScreenOffReceiver() {
        if (screenOffReceiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(screenOffReceiver, filter);
            }
            screenOffReceiverRegistered = true;
        } catch (Throwable ignored) {
            screenOffReceiverRegistered = false;
        }
    }

    private void refreshImePackages() {
        imePackages.clear();
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                List<InputMethodInfo> list = imm.getInputMethodList();
                if (list != null) {
                    for (InputMethodInfo imi : list) {
                        if (imi != null && imi.getPackageName() != null) {
                            imePackages.add(imi.getPackageName());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void registerStateReceiver() {
        if (receiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter(ACTION_STATE_CHANGED);
            filter.addAction(SkipRules.ACTION_RULES_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(stateReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Throwable ignored) {
            receiverRegistered = false;
        }
    }

    /** 开关关闭时把 eventTypes 置 0：系统不再派发事件，后台开销为零。 */
    private void applyEnabled() {
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) {
                return;
            }
            info.eventTypes = SkipState.isEnabled()
                    ? (AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    | AccessibilityEvent.TYPE_WINDOWS_CHANGED)
                    : 0;
            if (SkipState.isEnabled()) {
                info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            }
            setServiceInfo(info);
            if (SkipState.isGuardEnabled(this)) {
                GuardService.refresh(this);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateScreenSize();
    }

    private void updateScreenSize() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        screenWidth = dm.widthPixels;
        screenHeight = dm.heightPixels;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || !SkipState.isEnabled()) {
            return;
        }
        if (powerManager != null && !powerManager.isInteractive()) {
            return;
        }
        int eventType = event.getEventType();
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs == null ? "" : pkgCs.toString();
        if (pkg.isEmpty()) {
            if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
                pkg = getActiveAppPackage();
            }
            if (pkg == null || pkg.isEmpty()) {
                return;
            }
        }
        lastEventAt = SystemClock.elapsedRealtime();
        if (probeBroken) {
            probeBroken = false;
            if (SkipState.isGuardEnabled(this)) {
                GuardService.refresh(this);
            }
        }
        debug(pkg, eventType);
        if (DEBUG && eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.i(TAG, "state " + pkg + " cls=" + event.getClassName());
        }
        long now = SystemClock.uptimeMillis();
        if (isIgnoredPackage(pkg)) {
            boolean isSelfOrHome = pkg.equals(getPackageName())
                    || (homePackage != null && pkg.equals(homePackage))
                    || "com.miui.home".equals(pkg);
            boolean relevantHomeEvent = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || ((eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    || eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
                    && now - sessionStartedAt > 1_000L);
            if (isSelfOrHome && relevantHomeEvent) {
                leftAppSinceEvent = true;
                if (pkg.equals(getPackageName())) {
                    endSession();
                }
            }
            return;
        }

        // 快路径：同一应用连续内容变化且未离开/未切页时，15 秒窗口外或冷却期内直接返回，跳过跨进程 getRawActiveWindowPackage()
        if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && pkg.equals(foregroundPackage)
                && !leftAppSinceEvent
                && now - lastAppEventAt <= SESSION_GAP_MS) {
            lastAppEventAt = now;
            if (isSessionCompleted()
                    || now - sessionStartedAt > SESSION_WINDOW_MS
                    || scanCount >= MAX_SCANS
                    || SkipRules.isExcluded(this, pkg, foregroundClass)
                    || (lastScanAt != 0 && now - lastScanAt < MIN_SCAN_INTERVAL_MS)
                    || (lastActionClickAt != 0 && now - lastActionClickAt < CLICK_COOLDOWN_MS)) {
                return;
            }
        }

        String rawActivePkg = getRawActiveWindowPackage();
        if (getPackageName().equals(rawActivePkg)) {
            endSession();
            return;
        }
        if (((homePackage != null && homePackage.equals(rawActivePkg)) || "com.miui.home".equals(rawActivePkg))
                && now - sessionStartedAt > 1_000L) {
            leftAppSinceEvent = true;
        }
        // 核对当前屏幕真实非忽略活动应用：仅当屏幕已明确属于另一个真实应用且当前为非窗口切换事件时，
        // 防止旧应用退场时的尾随事件反抢新应用会话；若桌面退场动画尚未结束（activeAppPkg 为 null），不得屏蔽新应用事件
        String activeAppPkg = (rawActivePkg != null && !isIgnoredPackage(rawActivePkg)) ? rawActivePkg : null;
        if (activeAppPkg != null && !pkg.equals(activeAppPkg)
                && eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            pkg = activeAppPkg;
        }

        boolean pkgChanged = !pkg.equals(foregroundPackage);
        if (pkgChanged && foregroundPackage != null && !isSessionCompleted()
                && now - sessionStartedAt < PULSE_WINDOW_MS
                && eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (foregroundPackage.equals(activeAppPkg)) {
                return;
            }
        }

        String cls = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && event.getClassName() != null
                ? event.getClassName().toString()
                : null;
        boolean activityChanged = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && looksLikeActivity(cls)
                && !cls.equals(foregroundClass);
        boolean splashActivity = isSplashLikeActivity(cls) && !SkipRules.isExcluded(this, pkg, cls);
        boolean resumedSameActivity = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && looksLikeActivity(cls)
                && cls.equals(foregroundClass)
                && now - lastAppEventAt > SESSION_GAP_MS;
        boolean fullNewSession = pkgChanged || leftAppSinceEvent
                || (activityChanged && (splashActivity || now - lastAppEventAt > SESSION_GAP_MS))
                || resumedSameActivity;
        if (fullNewSession) {
            boolean keepFallbackClass = !pkgChanged && !leftAppSinceEvent;
            startSession(pkg, now, true, keepFallbackClass, true);
        } else if (eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                && now - lastAppEventAt > 30_000L) {
            // 同页面长时间静默后出现纯内容事件（如延迟弹窗广告）：仅重开事件扫描窗口，不启动高频脉冲
            startSession(pkg, now, true, true, false);
        }
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // 只记 Activity 类名：窗口事件里还会掺 View/FrameLayout 之类，会把真实页面覆盖掉
            if (looksLikeActivity(cls)) {
                foregroundClass = cls;
                inheritedClass = null;
            }
        }
        lastAppEventAt = now;

        if (SkipRules.isExcluded(this, pkg, foregroundClass)) {
            if (DEBUG) {
                Log.i(TAG, "excluded scene " + pkg + "/" + SkipRules.simpleClass(foregroundClass));
            }
            return;
        }
        if (isSessionCompleted()) {
            return;
        }
        if (now - sessionStartedAt > SESSION_WINDOW_MS) {
            return;
        }
        if (scanCount >= MAX_SCANS) {
            return;
        }
        if (lastScanAt != 0 && now - lastScanAt < MIN_SCAN_INTERVAL_MS) {
            return;
        }
        if (lastActionClickAt != 0 && now - lastActionClickAt < CLICK_COOLDOWN_MS) {
            return;
        }
        scanInternal(now, event);
    }

    private boolean looksLikeActivity(String cls) {
        if (cls == null || cls.isEmpty()) {
            return false;
        }
        return !cls.startsWith("android.")
                && !cls.startsWith("androidx.")
                && !cls.startsWith("com.android.internal.");
    }

    private void startSession(String pkg, long now, boolean resetClass, boolean keepFallbackClass) {
        startSession(pkg, now, resetClass, keepFallbackClass, true);
    }

    private boolean supportsPopupClose(String pkg) {
        return PKG_MAIMAI.equals(pkg);
    }

    private boolean isSessionCompleted() {
        if (foregroundPackage == null) {
            return true;
        }
        if (supportsPopupClose(foregroundPackage)) {
            return popupClosedThisSession;
        }
        return splashSkippedThisSession;
    }

    private boolean isSplashLikeActivity(String cls) {
        if (cls == null || cls.isEmpty()) {
            return false;
        }
        String lower = cls.toLowerCase(Locale.ROOT);
        return lower.contains("splash") || lower.contains("launchad")
                || lower.contains("adactivity") || lower.contains("hotstartad");
    }

    private void startSession(String pkg, long now, boolean resetClass, boolean keepFallbackClass, boolean startPulse) {
        String prevClass = foregroundClass;
        foregroundPackage = pkg;
        leftAppSinceEvent = false;
        pulseActive = startPulse;
        if (resetClass) {
            foregroundClass = null;
            inheritedClass = keepFallbackClass ? prevClass : null;
        } else {
            inheritedClass = null;
        }
        sessionStartedAt = now;
        sessionIndex++;
        scanCount = 0;
        actionAttempts = 0;
        gestureAttempts = 0;
        popupActionAttempts = 0;
        popupGestureAttempts = 0;
        pendingTargetIsPopup = false;
        recorded = false;
        splashSkippedThisSession = false;
        popupClosedThisSession = false;
        lastEventSourceRoot = null;
        snapshotNodeCount = 0;
        lastScanAt = 0;
        handler.removeCallbacks(delayedScan);
        if (startPulse) {
            // 启动前 10 秒内执行脉冲延迟扫描，覆盖延迟渲染的开屏广告与悬浮弹窗
            handler.postDelayed(delayedScan, FIRST_DELAYED_SCAN_MS);
        }
        if (DEBUG) {
            Log.i(TAG, "session#" + sessionIndex + " " + pkg + " pulse=" + startPulse);
        }
    }

    private void endSession() {
        foregroundPackage = null;
        foregroundClass = null;
        inheritedClass = null;
        pulseActive = false;
        splashSkippedThisSession = true;
        popupClosedThisSession = true;
        pendingTargetIsPopup = false;
        lastEventSourceRoot = null;
        handler.removeCallbacks(delayedScan);
    }

    private boolean isIgnoredPackage(String pkg) {
        if (pkg.equals(getPackageName())) {
            return true;
        }
        if (imePackages.contains(pkg)
                || pkg.contains(".inputmethod")
                || pkg.startsWith("com.sohu.inputmethod")
                || pkg.startsWith("com.baidu.input")
                || pkg.equals("com.tencent.wetype")) {
            return true;
        }
        if (pkg.equals("android")
                || pkg.equals("com.android.systemui")
                || pkg.equals("miui.systemui.plugin")
                || pkg.equals("com.miui.home")
                || pkg.equals("com.miui.securitycenter")
                || pkg.equals("com.miui.aod")
                || pkg.equals("com.miui.personalassistant")
                || pkg.equals("com.android.quicksearchbox")
                || pkg.equals("com.google.android.googlequicksearchbox")
                || pkg.equals("com.miui.weather2")
                || pkg.equals("com.miui.notification")
                || pkg.equals("com.miui.misound")
                || pkg.equals("com.miui.audiomonitor")
                || pkg.equals("com.xiaomi.barrage")
                || pkg.equals("com.miui.touchassistant")
                || pkg.equals("com.miui.contentcatcher")
                || pkg.equals("com.xiaomi.aiasst.vision")
                || pkg.equals("com.xiaomi.aiasst.service")
                || pkg.equals("com.miui.securitycore")
                || pkg.equals("com.miui.powerkeeper")
                || pkg.equals("com.miui.cleanmaster")
                || pkg.equals("com.miui.screenrecorder")
                || pkg.equals("com.miui.voiceassist")
                || pkg.equals("com.android.permissioncontroller")
                || pkg.equals("com.google.android.permissioncontroller")
                || pkg.equals("dev.local.dailycheckin")) {
            return true;
        }
        return homePackage != null && homePackage.equals(pkg);
    }

    private String getRawActiveWindowPackage() {
        try {
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (active != null && active.getPackageName() != null) {
                String p = active.getPackageName().toString();
                if (!p.isEmpty()) {
                    return p;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        continue;
                    }
                    if (!window.isActive() && !window.isFocused()) {
                        continue;
                    }
                    AccessibilityNodeInfo root = window.getRoot();
                    if (root != null && root.getPackageName() != null) {
                        String p = root.getPackageName().toString();
                        if (!p.isEmpty()) {
                            return p;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String getActiveAppPackage() {
        String p = getRawActiveWindowPackage();
        return (p != null && !isIgnoredPackage(p)) ? p : null;
    }

    private void scanInternal(long now, AccessibilityEvent triggerEvent) {
        if (foregroundPackage == null || isSessionCompleted()) {
            return;
        }
        if (SkipRules.isExcluded(this, foregroundPackage, foregroundClass)) {
            return;
        }
        if (now - sessionStartedAt > SESSION_WINDOW_MS) {
            return;
        }
        if (now < sessionStartedAt + MIN_SETTLE_MS) {
            return;
        }
        if (scanCount == 0 && foregroundClass == null && now < sessionStartedAt + WAIT_ACTIVITY_CLASS_MS) {
            return;
        }
        if (foregroundClass == null && inheritedClass != null) {
            foregroundClass = inheritedClass;
            inheritedClass = null;
            if (SkipRules.isExcluded(this, foregroundPackage, foregroundClass)) {
                return;
            }
        }
        if (scanCount >= MAX_SCANS) {
            return;
        }
        if (lastScanAt != 0 && now - lastScanAt < MIN_SCAN_INTERVAL_MS) {
            return;
        }
        if (lastActionClickAt != 0 && now - lastActionClickAt < CLICK_COOLDOWN_MS) {
            return;
        }
        if (powerManager != null && !powerManager.isInteractive()) {
            return;
        }

        List<AccessibilityNodeInfo> roots = collectRoots(foregroundPackage, triggerEvent);
        if (roots.isEmpty()) {
            // 若本次会话已经执行过点击且前台窗口已切离该应用（例如广告 Activity finish 回桌面），立即收口计次并结束脉冲
            if ((actionAttempts > 0 || gestureAttempts > 0
                    || popupActionAttempts > 0 || popupGestureAttempts > 0)
                    && now - lastActionClickAt >= 180L) {
                String rawActivePkg = getRawActiveWindowPackage();
                if (rawActivePkg != null && !foregroundPackage.equals(rawActivePkg)) {
                    recordOnce(foregroundPackage);
                    endSession();
                    return;
                }
            }
            // 窗口正在切换、根节点尚未就绪：不扣减节流时间与扫描额度，保证下一条就绪事件可立即扫描
            if (DEBUG) {
                Log.i(TAG, "scan " + foregroundPackage + " no window");
            }
            if (scanCount == 0) {
                SkipState.lastScan = "旧窗口（等待 " + foregroundPackage + "）";
            }
            if (pulseActive && now - sessionStartedAt < PULSE_WINDOW_MS) {
                handler.removeCallbacks(delayedScan);
                handler.postDelayed(delayedScan, 160);
            }
            return;
        }

        lastScanAt = now;
        scanCount++;

        boolean allowSplash = !splashSkippedThisSession;
        boolean allowPopup = supportsPopupClose(foregroundPackage) && !popupClosedThisSession;
        SkipMatcher.MatchResult match = null;
        for (AccessibilityNodeInfo root : roots) {
            SkipMatcher.MatchResult found = SkipMatcher.findTarget(
                    root, screenWidth, screenHeight, foregroundPackage, allowSplash, allowPopup);
            if (found != null) {
                if (match == null || (!found.isPopup && match.isPopup)) {
                    match = found;
                }
                if (!match.isPopup) {
                    break;
                }
            }
        }
        AccessibilityNodeInfo target = match == null ? null : match.node;
        if (DEBUG) {
            if (target != null) {
                Rect rb = new Rect();
                target.getBoundsInScreen(rb);
                Log.i(TAG, "HIT pkg=" + foregroundPackage + " mode=" + match.reason
                        + " text=" + target.getText()
                        + " desc=" + target.getContentDescription()
                        + " id=" + target.getViewIdResourceName()
                        + " click=" + target.isClickable()
                        + " bounds=" + rb.toShortString()
                        + " scan=" + scanCount + " roots=" + roots.size());
            } else {
                Log.i(TAG, "MISS pkg=" + foregroundPackage + " scan=" + scanCount + " roots=" + roots.size());
            }
        }
        if ((target == null || (match.isPopup && !pendingTargetIsPopup))
                && (actionAttempts > 0 || gestureAttempts > 0)) {
            splashSkippedThisSession = true;
            actionAttempts = 0;
            gestureAttempts = 0;
            recordOnce(foregroundPackage);
            if (target == null) {
                if (isSessionCompleted()) {
                    handler.removeCallbacks(delayedScan);
                } else if (pulseActive && now - sessionStartedAt < PULSE_WINDOW_MS) {
                    handler.removeCallbacks(delayedScan);
                    handler.postDelayed(delayedScan, PULSE_INTERVAL_MS);
                }
                return;
            }
        }
        if (target == null) {
            if (pendingTargetIsPopup && (popupActionAttempts > 0 || popupGestureAttempts > 0)) {
                popupClosedThisSession = true;
                pendingTargetIsPopup = false;
                recordOnce(foregroundPackage);
                handler.removeCallbacks(delayedScan);
                return;
            }
            SkipState.lastScan = foregroundPackage + " 会话#" + sessionIndex + " 第" + scanCount
                    + "次扫描：未命中（" + roots.size() + " 个窗口）";
            saveSnapshot(roots);
            if (DEBUG) {
                dumpTree(roots.get(0));
            }
            return;
        }
        lastHitLabel = target.getText() == null
                ? (target.getContentDescription() == null
                ? (match.isPopup ? "悬浮弹窗关闭" : "?")
                : target.getContentDescription().toString())
                : target.getText().toString();
        SkipState.lastScan = foregroundPackage + " 会话#" + sessionIndex + " 第" + scanCount
                + "次扫描：命中 " + lastHitLabel;

        pendingTargetIsPopup = match.isPopup;
        String skipped = foregroundPackage;
        int result = click(target, match.isPopup);
        if (result == CLICK_NONE) {
            return;
        }
        if (result == CLICK_ACTION) {
            if (match.isPopup) {
                popupActionAttempts++;
            } else {
                actionAttempts++;
            }
            lastActionClickAt = now;
            recordOnce(skipped);
            // 240ms 后回查一次，若广告/弹窗 SDK 忽略了 ACTION_CLICK 则自动降级为手势坐标点击
            handler.removeCallbacks(delayedScan);
            handler.postDelayed(delayedScan, ACTION_VERIFY_MS);
            return;
        }
        // 手势是异步的：更新防抖时间以免切换动画中重复触发点穿首页，完成后由回调与补扫确认
        lastActionClickAt = now;
        if (match.isPopup) {
            popupGestureAttempts++;
            if (popupGestureAttempts >= MAX_POPUP_GESTURE_ATTEMPTS) {
                recordOnce(skipped);
                popupClosedThisSession = true;
                pendingTargetIsPopup = false;
                handler.removeCallbacks(delayedScan);
            }
        } else {
            gestureAttempts++;
            if (gestureAttempts >= MAX_GESTURE_ATTEMPTS) {
                recordOnce(skipped);
                splashSkippedThisSession = true;
                pendingTargetIsPopup = false;
                if (isSessionCompleted()) {
                    handler.removeCallbacks(delayedScan);
                }
            }
        }
    }

    /**
     * 收集当前前台包名下的所有有效窗口根节点。
     * 按系统 Z-order 从上到下优先收集 getWindows()（使高层开屏浮层优先于底层主页面），
     * 并始终合并 event.getSource() 回溯根（绕过 HyperOS 动画窗切换时的 wait for adding window timeout），
     * 延迟扫描时用刷新后的 lastEventSourceRoot 兜底。
     */
    private List<AccessibilityNodeInfo> collectRoots(String pkg, AccessibilityEvent triggerEvent) {
        List<AccessibilityNodeInfo> roots = new ArrayList<>(4);
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null) {
                        continue;
                    }
                    AccessibilityNodeInfo root = null;
                    try {
                        root = window.getRoot();
                    } catch (Throwable ignored) {
                    }
                    if (!isValidRoot(root) || containsSameRoot(roots, root)) {
                        continue;
                    }
                    roots.add(root);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            AccessibilityNodeInfo active = getRootInActiveWindow();
            if (isValidRoot(active) && !containsSameRoot(roots, active)) {
                roots.add(active);
            }
        } catch (Throwable ignored) {
        }
        List<AccessibilityNodeInfo> mine = new ArrayList<>(roots.size() + 1);
        for (AccessibilityNodeInfo root : roots) {
            CharSequence rootPkg = root.getPackageName();
            if (pkg != null && rootPkg != null && pkg.equals(rootPkg.toString())) {
                mine.add(root);
            }
        }
        if (triggerEvent != null) {
            try {
                AccessibilityNodeInfo src = triggerEvent.getSource();
                if (src != null) {
                    AccessibilityNodeInfo top = src;
                    for (int i = 0; i < 40; i++) {
                        AccessibilityNodeInfo p = top.getParent();
                        if (p == null) {
                            break;
                        }
                        top = p;
                    }
                    CharSequence topPkg = top.getPackageName();
                    if (pkg != null && topPkg != null && pkg.equals(topPkg.toString()) && isValidRoot(top)) {
                        lastEventSourceRoot = top;
                        if (!containsSameRoot(mine, top)) {
                            mine.add(0, top);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        } else if (lastEventSourceRoot != null) {
            try {
                if (lastEventSourceRoot.refresh()) {
                    CharSequence cachedPkg = lastEventSourceRoot.getPackageName();
                    if (pkg != null && cachedPkg != null && pkg.equals(cachedPkg.toString())
                            && isValidRoot(lastEventSourceRoot)
                            && !containsSameRoot(mine, lastEventSourceRoot)) {
                        mine.add(0, lastEventSourceRoot);
                    }
                } else {
                    lastEventSourceRoot = null;
                }
            } catch (Throwable ignored) {
                lastEventSourceRoot = null;
            }
        }
        return mine;
    }

    private boolean containsSameRoot(List<AccessibilityNodeInfo> roots, AccessibilityNodeInfo node) {
        for (AccessibilityNodeInfo existing : roots) {
            if (existing.equals(node)) {
                return true;
            }
        }
        return false;
    }

    private int click(AccessibilityNodeInfo node, boolean isPopup) {
        int currentActionAttempts = isPopup ? popupActionAttempts : actionAttempts;
        // 若此前已尝试过 ACTION_CLICK 但“跳过/关闭”节点仍在，说明该 SDK 要求真实触摸坐标，直接走手势点击
        if (currentActionAttempts == 0) {
            AccessibilityNodeInfo cur = node;
            Rect nodeBounds = new Rect();
            node.getBoundsInScreen(nodeBounds);
            Rect cb = new Rect();
            for (int depth = 0; depth < 4 && cur != null; depth++) {
                if (depth > 0 && screenWidth > 0 && screenHeight > 0) {
                    cur.getBoundsInScreen(cb);
                    if (isPopup) {
                        int maxW = Math.max((int) (nodeBounds.width() * 1.8f), (int) (screenWidth * 0.12f));
                        int maxH = Math.max((int) (nodeBounds.height() * 1.8f), (int) (screenHeight * 0.06f));
                        if (cb.width() > maxW || cb.height() > maxH) {
                            break;
                        }
                    } else {
                        // 防止向上回溯到半屏/全屏的广告海报容器导致误点广告
                        if (cb.width() > screenWidth / 2 || cb.height() > screenHeight / 8) {
                            break;
                        }
                    }
                }
                if (cur.isClickable() && cur.isEnabled()) {
                    if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        if (DEBUG) {
                            Log.i(TAG, "click-node depth=" + depth + " popup=" + isPopup + " cls=" + cur.getClassName());
                        }
                        return CLICK_ACTION;
                    }
                    break;
                }
                AccessibilityNodeInfo parent = cur.getParent();
                if (parent == null) {
                    break;
                }
                cur = parent;
            }
        }
        if (DEBUG) {
            Log.i(TAG, "click-node skipped/failed, fallback to gesture popup=" + isPopup);
        }
        return gestureTap(node) ? CLICK_GESTURE : CLICK_NONE;
    }

    /** 节点不可点击或广告 SDK 拦截虚拟点击时的兜底：真实坐标轻点。 */
    private boolean gestureTap(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return false;
        }
        Path path = new Path();
        path.moveTo(bounds.centerX(), bounds.centerY());
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 55);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        try {
            return dispatchGesture(gesture, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription g) {
                    if (DEBUG) {
                        Log.i(TAG, "gesture completed");
                    }
                    if (foregroundPackage == null) {
                        return;
                    }
                    if (pendingTargetIsPopup) {
                        if (popupGestureAttempts >= MAX_POPUP_GESTURE_ATTEMPTS) {
                            recordOnce(foregroundPackage);
                            popupClosedThisSession = true;
                            pendingTargetIsPopup = false;
                        } else {
                            handler.removeCallbacks(delayedScan);
                            handler.postDelayed(delayedScan, GESTURE_RETRY_MS);
                        }
                    } else if (gestureAttempts >= MAX_GESTURE_ATTEMPTS) {
                        recordOnce(foregroundPackage);
                        splashSkippedThisSession = true;
                    } else {
                        // 回查一次：广告还在就再点，消失则结束
                        handler.removeCallbacks(delayedScan);
                        handler.postDelayed(delayedScan, GESTURE_RETRY_MS);
                    }
                }

                @Override
                public void onCancelled(GestureDescription g) {
                    if (DEBUG) {
                        Log.i(TAG, "gesture cancelled");
                    }
                    if (foregroundPackage != null) {
                        handler.removeCallbacks(delayedScan);
                        handler.postDelayed(delayedScan, 220);
                    }
                }
            }, null);
        } catch (Throwable t) {
            if (DEBUG) {
                Log.i(TAG, "gesture failed " + t);
            }
            return false;
        }
    }

    /** 仅调试：把当前窗口前 40 个节点的结构打到 logcat，用于分析未命中的广告。 */
    private void dumpTree(AccessibilityNodeInfo root) {
        try {
            ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
            queue.add(root);
            int n = 0;
            while (!queue.isEmpty() && n < 40) {
                AccessibilityNodeInfo node = queue.poll();
                n++;
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                Log.i(TAG, "  #" + n + " " + node.getClassName()
                        + " text=" + node.getText()
                        + " desc=" + node.getContentDescription()
                        + " id=" + node.getViewIdResourceName()
                        + " click=" + node.isClickable()
                        + " vis=" + node.isVisibleToUser()
                        + " " + r.toShortString());
                int children = node.getChildCount();
                for (int i = 0; i < children; i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 未命中时把当前窗口前 40 个节点的结构缓存在内存，供主界面诊断区查看（零磁盘写入）。
     * 若同一会话后续扫描拿到了更完整的节点树（例如从 9 节点的启动底图进入 30 节点的广告页），自动更新快照。
     */
    private void saveSnapshot(List<AccessibilityNodeInfo> roots) {
        if (snapshotNodeCount >= 35) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            int n = 0;
            for (AccessibilityNodeInfo root : roots) {
                if (!isValidRoot(root)) {
                    continue;
                }
                sb.append("== window ").append(root.getPackageName()).append(" ==\n");
                ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
                queue.add(root);
                while (!queue.isEmpty() && n < 40) {
                    AccessibilityNodeInfo node = queue.poll();
                    n++;
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    sb.append(node.getClassName()).append('|')
                            .append(node.getText() == null ? "" : node.getText()).append('|')
                            .append(node.getContentDescription() == null ? "" : node.getContentDescription()).append('|')
                            .append(node.getViewIdResourceName() == null ? "" : node.getViewIdResourceName()).append('|')
                            .append(r.left).append(',').append(r.top).append(',')
                            .append(r.right).append(',').append(r.bottom).append('\n');
                    int children = node.getChildCount();
                    for (int i = children - 1; i >= 0; i--) {
                        AccessibilityNodeInfo child = node.getChild(i);
                        if (child != null) {
                            queue.add(child);
                        }
                    }
                }
            }
            if (n <= 1 || n <= snapshotNodeCount) {
                return;
            }
            snapshotNodeCount = n;
            debugSnapshot = sb.toString();
        } catch (Throwable ignored) {
        }
    }

    private void recordOnce(String pkg) {
        if (!recorded && pkg != null) {
            recorded = true;
            recordSkip(pkg);
        }
    }

    private void recordSkip(String pkg) {
        try {
            lastSkipPkg = pkg;
            lastSkipClass = foregroundClass;
            lastSkipLabel = lastHitLabel;
            lastSkipAt = SystemClock.elapsedRealtime();
            SkipRules.recordSkip(this, pkg, foregroundClass, lastHitLabel);
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            int count = sp.getInt(KEY_COUNT, 0) + 1;
            sp.edit().putInt(KEY_COUNT, count).putString(KEY_LAST, pkg).apply();
            Log.i(TAG, "skipped " + pkg + " count=" + count);
            // 通知栏的“已跳过 N 次”即时刷新（事件驱动，不轮询）
            if (SkipState.isGuardEnabled(this)) {
                GuardService.refresh(this);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
        // no-op
    }

    @Override
    public boolean onUnbind(Intent intent) {
        connected = false;
        connectedAt = 0;
        probeBroken = false;
        if (instance == this) {
            instance = null;
        }
        A11yKeeper.notifyStateChanged();
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putLong("last_unbind", System.currentTimeMillis()).apply();
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "service unbound");
        if (SkipState.isGuardEnabled(this)) {
            GuardService.refresh(this);
            if (A11yKeeper.canAutoHeal(this)) {
                A11yKeeper.ensureReadyAsync(this, false, "a11y-unbind");
            }
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        connected = false;
        connectedAt = 0;
        probeBroken = false;
        if (instance == this) {
            instance = null;
        }
        A11yKeeper.notifyStateChanged();
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try {
                unregisterReceiver(stateReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
        if (screenOffReceiverRegistered) {
            try {
                unregisterReceiver(screenOffReceiver);
            } catch (Throwable ignored) {
            }
            screenOffReceiverRegistered = false;
        }
        super.onDestroy();
    }
}
