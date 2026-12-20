package com.autoskip.app;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 开屏广告“跳过/关闭”按钮识别器（v2）。
 *
 * 与 v1 的差异：
 *  - 不再用 findAccessibilityNodeInfosByText 全局检索文案（搜“关闭”会把整页按钮都捞进来），
 *    改成对当前窗口树做有界 BFS（深度/节点数双上限），逐节点打分；
 *  - 文案从“前缀匹配”改为“标签形态”判定，覆盖服务端下发的多种模板：
 *    “跳过5”“4 关闭”“5s 跳过”“跳过广告”“关闭广告”“skip” 等；
 *  - 用位置/尺寸/层级/可点击性做防误点约束，低置信的“关闭”必须落在屏幕角落。
 */
final class SkipMatcher {

    /** 命中后用于排除“跳过更新 / 跳过登录”这类非广告控件。 */
    private static final String[] BLOCK_WORDS = {
            "更新", "升级", "登录", "注册", "验证", "权限", "设置",
            "引导", "教程", "安装", "下载", "评分", "评价", "取消",
            "绑定", "跳过此步", "跳过此引", "跳过此教", "跳过此页", "跳过此项",
            "全部", "暂不", "下次", "以后", "拒绝", "同意",
            "login", "signin", "signup", "update", "upgrade", "tutorial",
            "guide", "step", "setup", "verify", "bind", "account",
            "permission", "cancel", "decline", "agree"
    };

    private static final String[] POPUP_IGNORE_ID_PREFIXES_OR_WORDS = {
            "audio_", "music_", "player_", "notifibar", "search_", "input_",
            "publish_", "comment_", "job_card", "topic_", "closeai", "toolbar_",
            "action_mode", "clipboard", "sobot", "gift", "tab_", "link_", "panel_"
    };

    private static final String[] SPLASH_IGNORE_ID_WORDS = {
            "mall_", "coupon_", "live_", "pk_", "capture_", "cart_", "pay_",
            "resend_", "radar_", "reward", "snackbar", "snack_bar"
    };

    private static final String[] EXACT_SPLASH_COUNTDOWN_IDS = {
            "count_down", "count_down2", "count_down_view", "countdown_title",
            "sp_countdown_btn", "sp_countdown_text", "ad_tag_count_down_view",
            "splash_countdown", "ad_skip", "splash_skip"
    };

    private static final String[] EXACT_POPUP_CLOSE_IDS = {
            "layout_fab_close", "adshow_close", "egg_close",
            "feed_push_close_iv", "advideobannercloseiv"
    };

    private static final String[] GENERIC_POPUP_CLOSE_IDS = {
            "fab_close", "float_close", "float_ad_close", "pendant_close",
            "popup_ad_close", "ad_popup_close", "suspend_close", "hover_ad_close"
    };

    private static final String PKG_MAIMAI = "com.taou.maimai";

    private static final int MAX_DEPTH = 24;
    private static final int MAX_NODES = 1200;
    private static final int MAX_LABEL_LEN = 14;

    /** 高置信文案（跳过/skip/关闭广告/倒计时+关闭）的命中阈值。 */
    private static final int SCORE_SKIP = 44;
    /** 低置信文案（只有“关闭”）的命中阈值，且必须落在角落。 */
    private static final int SCORE_CLOSE = 42;
    /** 低置信文案要求的最小角落加分。 */
    private static final int NEED_CORNER = 8;

    static final class MatchResult {
        final AccessibilityNodeInfo node;
        final boolean isPopup;
        final String reason;

        MatchResult(AccessibilityNodeInfo node, boolean isPopup, String reason) {
            this.node = node;
            this.isPopup = isPopup;
            this.reason = reason;
        }
    }

    private SkipMatcher() {
    }

    /**
     * @return 最可能是开屏广告跳过/关闭按钮的节点；没有则返回 null。
     */
    static AccessibilityNodeInfo findSkipNode(AccessibilityNodeInfo root, int screenWidth, int screenHeight) {
        MatchResult res = findTarget(root, screenWidth, screenHeight, "", true, false);
        return res == null ? null : res.node;
    }

    /**
     * 查找开屏跳过按钮或悬浮广告弹窗关闭按钮。当 allowSplash 为 true 时优先返回开屏跳过命中。
     */
    static MatchResult findTarget(AccessibilityNodeInfo root, int screenWidth, int screenHeight,
                                  String pkg, boolean allowSplash, boolean allowPopup) {
        if (root == null || (!allowSplash && !allowPopup)) {
            return null;
        }
        Candidate bestSplash = null;
        Candidate bestPopup = null;
        boolean isMaimai = PKG_MAIMAI.equals(pkg);
        ArrayDeque<NodeDepth> queue = new ArrayDeque<>();
        queue.add(new NodeDepth(root, 0));
        int visited = 0;
        while (!queue.isEmpty() && visited < MAX_NODES) {
            NodeDepth current = queue.poll();
            visited++;
            if (current.depth > 0) {
                if (allowSplash) {
                    Candidate c = evaluate(current.node, current.depth, screenWidth, screenHeight);
                    if (c != null && (bestSplash == null || c.score > bestSplash.score)) {
                        bestSplash = c;
                    }
                }
                if (allowPopup) {
                    Candidate p = evaluatePopupClose(current.node, current.depth, screenWidth, screenHeight);
                    if (p != null && (bestPopup == null || p.score > bestPopup.score)) {
                        bestPopup = p;
                    }
                }
            }
            if (current.depth >= MAX_DEPTH) {
                continue;
            }
            int children = current.node.getChildCount();
            // 逆序入队（高 Z-order 浮层先于底层信息流）并跳过不可见子树（如离屏 ViewPager 分页），避免广告节点被挤出 MAX_NODES
            for (int i = children - 1; i >= 0; i--) {
                AccessibilityNodeInfo child = current.node.getChild(i);
                if (child != null && child.isVisibleToUser()) {
                    queue.add(new NodeDepth(child, current.depth + 1));
                }
            }
        }
        if (allowSplash && bestSplash != null) {
            int need = bestSplash.labelScore >= 40 ? SCORE_SKIP : SCORE_CLOSE;
            if ((bestSplash.labelScore >= 40 || bestSplash.corner >= NEED_CORNER)
                    && bestSplash.score >= need) {
                return new MatchResult(bestSplash.node, false, "SPLASH");
            }
        }
        if (allowPopup) {
            if (bestPopup != null) {
                return new MatchResult(bestPopup.node, true, "POPUP_ID");
            }
            if (isMaimai && screenWidth > 0 && screenHeight > 0) {
                MatchResult adMarked = findMaimaiAdMarkedClose(root, screenWidth, screenHeight);
                if (adMarked != null) {
                    return adMarked;
                }
                MatchResult floatingClose = findMaimaiFloatingPopupClose(root, screenWidth, screenHeight);
                if (floatingClose != null) {
                    return floatingClose;
                }
            }
        }
        return null;
    }

    private static Candidate evaluate(AccessibilityNodeInfo node, int depth,
                                      int screenWidth, int screenHeight) {
        if (node == null || !node.isVisibleToUser() || !node.isEnabled()) {
            return null;
        }
        String text = asText(node.getText());
        String desc = asText(node.getContentDescription());
        if (containsBlockedWord(text) || containsBlockedWord(desc)) {
            return null;
        }
        String viewId = node.getViewIdResourceName();

        int label = Math.max(labelScore(text), labelScore(desc));
        int idBonus = idScore(viewId);
        if (label == 0 && idBonus == 0) {
            return null;
        }
        if (label == 0 && (!isSplashIdOnlyLabel(text) || !isSplashIdOnlyLabel(desc))) {
            return null;
        }

        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return null;
        }

        boolean clickable = node.isClickable() || hasClickableAncestor(node, 3);
        int score = label > 0 ? label : (24 + idBonus);
        if (label > 0) {
            score += idBonus;
        }
        if (clickable) {
            score += 10;
        }

        int corner = 0;
        boolean inTopRightEdge = false;
        boolean inBottomRightEdge = false;
        boolean inSplashIdBottomRight = false;
        if (screenWidth > 0 && screenHeight > 0) {
            int cx = bounds.centerX();
            int cy = bounds.centerY();
            if (cy < screenHeight * 0.30f && cx > screenWidth * 0.55f) {
                corner = 10; // 右上角：开屏广告最常见位置
                inTopRightEdge = cy < screenHeight * 0.25f;
            } else if (cy > screenHeight * 0.68f && cx > screenWidth * 0.52f) {
                // 右下角：微博 / B 站 / 第三方开屏聚合 SDK 常用位置，与右上角同等优先
                corner = (cy > screenHeight * 0.72f && cx > screenWidth * 0.55f) ? 10 : 8;
                inBottomRightEdge = cy > screenHeight * 0.84f && cx > screenWidth * 0.65f;
                inSplashIdBottomRight = cy > screenHeight * 0.68f && cx > screenWidth * 0.52f;
            } else if (cy < screenHeight * 0.25f && cx < screenWidth * 0.45f) {
                corner = 8;  // 左上角：少数开屏广告模板
            } else if (cy > screenHeight * 0.78f && cx < screenWidth * 0.42f) {
                corner = 6;  // 左下角：少数横屏或聚合 SDK 模板
            }
            score += corner;

            long area = (long) bounds.width() * bounds.height();
            long screenArea = (long) screenWidth * screenHeight;
            if (screenArea > 0 && area <= screenArea / 8) {
                score += 4; // 按钮一般不大
            }
            if (bounds.height() > screenHeight / 8 || bounds.width() > screenWidth * 0.55f) {
                score -= 8; // 排除整屏/半屏容器
            }
        }
        if (depth >= 3) {
            score += 2;
        }
        if (label == 0) {
            // 无“跳过/关闭”文案、仅凭明确开屏 viewId 识别的控件，必须落在右上角或右下角且尺寸紧凑
            if (screenWidth <= 0 || screenHeight <= 0) {
                return null;
            }
            if (!inTopRightEdge && !inSplashIdBottomRight) {
                return null;
            }
            if (bounds.width() > screenWidth * 0.40f || bounds.height() > screenHeight * 0.10f) {
                return null;
            }
            if (!clickable && idBonus < 12) {
                return null;
            }
        } else if (label < 40) {
            // 低置信的纯“关闭/点击关闭”只接受右上角顶部或右下角底边紧贴角落的小按钮，避免误点信息流卡片关闭按钮与弹窗居中关闭按钮
            if (screenWidth <= 0 || screenHeight <= 0) {
                return null;
            }
            if (!inTopRightEdge && !inBottomRightEdge) {
                return null;
            }
            if (!clickable || bounds.width() > screenWidth * 0.35f || bounds.height() > screenHeight * 0.09f) {
                return null;
            }
        }

        Candidate c = new Candidate();
        c.node = node;
        c.score = score;
        c.labelScore = label;
        c.corner = corner;
        return c;
    }

    /**
     * @return >=40 高置信（跳过/skip/关闭广告/倒计时关闭）；20~22 低置信（只有“关闭”）；0 不像。
     */
    private static int labelScore(String raw) {
        if (raw == null) {
            return 0;
        }
        String s = normalize(raw);
        if (s.isEmpty() || s.length() > MAX_LABEL_LEN) {
            return 0;
        }
        if (containsNormalizedBlocked(s)) {
            return 0;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.contains("skip")) {
            return 42;
        }
        if (s.contains("跳过") || s.contains("跳過")) {
            // “跳过5”“跳过广告”“5跳过”“5s跳过”“3s后可跳过”“跳過” 都算
            return 42;
        }
        if (s.contains("关闭广告") || s.contains("关闭开屏")
                || s.contains("關閉廣告") || s.contains("關閉開屏")) {
            return 42;
        }
        // “4关闭”“关闭4”“5s关闭”“4s×”“4×”“广告×” 这类带数字倒计时或广告字样 + 关闭/叉号组合
        if (s.length() <= 7 && (hasDigit(s) || s.contains("广告") || s.contains("廣告"))
                && (s.contains("关闭") || s.contains("關閉") || endsWithCross(s))) {
            return 40;
        }
        if (s.equals("关闭") || s.equals("關閉")) {
            return 20;
        }
        if (s.length() <= 5 && (s.endsWith("关闭") || s.startsWith("关闭")
                || s.endsWith("關閉") || s.startsWith("關閉"))) {
            return 22;
        }
        return 0;
    }

    private static boolean containsBlockedWord(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        String s = normalize(raw);
        return !s.isEmpty() && containsNormalizedBlocked(s);
    }

    private static boolean containsNormalizedBlocked(String normalized) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        for (String blocked : BLOCK_WORDS) {
            if (lower.contains(blocked)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSplashIdOnlyLabel(String raw) {
        if (raw == null) {
            return true;
        }
        String s = normalize(raw);
        if (s.isEmpty()) {
            return true;
        }
        if (isCrossSymbol(s)) {
            return true;
        }
        if (endsWithCross(s) && s.length() <= 6) {
            s = s.substring(0, s.length() - 1);
            if (s.equals("广告") || s.equals("廣告") || s.isEmpty()) {
                return true;
            }
        }
        if (s.length() > 4) {
            return false;
        }
        String body = s;
        if (body.endsWith("s") || body.endsWith("S") || body.endsWith("秒")) {
            body = body.substring(0, body.length() - 1);
        }
        if (body.isEmpty() || body.length() > 2) {
            return false;
        }
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isCrossSymbol(String s) {
        return s.equals("×") || s.equals("✕") || s.equals("✖") || s.equals("╳")
                || s.equals("x") || s.equals("X");
    }

    private static boolean endsWithCross(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        char last = s.charAt(s.length() - 1);
        return last == '×' || last == '✕' || last == '✖' || last == '╳';
    }

    private static boolean hasDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                return true;
            }
        }
        return false;
    }

    private static String extractViewIdName(String viewId) {
        if (viewId == null) {
            return "";
        }
        int idx = viewId.indexOf(":id/");
        return (idx >= 0 ? viewId.substring(idx + 4) : viewId).toLowerCase(Locale.ROOT);
    }

    /**
     * 只看资源名本身（:id/ 之后的部分），避免包名把寻常控件误判成跳过按钮。
     */
    private static int idScore(String viewId) {
        if (viewId == null) {
            return 0;
        }
        String name = extractViewIdName(viewId);
        for (String ignored : SPLASH_IGNORE_ID_WORDS) {
            if (name.contains(ignored)) {
                return 0;
            }
        }
        if (name.contains("skip") || name.contains("jump")) {
            return 12;
        }
        for (String exact : EXACT_SPLASH_COUNTDOWN_IDS) {
            if (name.equals(exact)) {
                return 12;
            }
        }
        if (name.contains("ad_close") || name.contains("splash_close")
                || name.contains("close_ad") || name.contains("close_splash")) {
            return 10;
        }
        if (name.contains("count_down") || name.contains("countdown")) {
            return 8;
        }
        return 0;
    }

    /**
     * Rule P1：按明确浮层/弹窗广告关闭按钮 ID 与紧凑尺寸评分。
     */
    private static Candidate evaluatePopupClose(AccessibilityNodeInfo node, int depth,
                                                int screenWidth, int screenHeight) {
        if (node == null || !node.isVisibleToUser() || !node.isEnabled()) {
            return null;
        }
        int idBonus = popupCloseIdScore(node.getViewIdResourceName());
        if (idBonus <= 0) {
            return null;
        }
        String text = asText(node.getText());
        String desc = asText(node.getContentDescription());
        if (containsBlockedWord(text) || containsBlockedWord(desc)) {
            return null;
        }
        if (!isPopupCloseLabel(text) || !isPopupCloseLabel(desc)) {
            return null;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.width() <= 0 || bounds.height() <= 0) {
            return null;
        }
        if (screenWidth > 0 && screenHeight > 0) {
            int maxW = Math.max(48, (int) (screenWidth * 0.14f));
            int maxH = Math.max(48, (int) (screenHeight * 0.08f));
            if (bounds.width() > maxW || bounds.height() > maxH) {
                return null;
            }
        }
        int score = idBonus + (node.isClickable() ? 10 : 0) + (depth >= 2 ? 2 : 0);
        Candidate c = new Candidate();
        c.node = node;
        c.score = score;
        c.labelScore = 0;
        c.corner = 0;
        return c;
    }

    private static int popupCloseIdScore(String viewId) {
        if (viewId == null) {
            return 0;
        }
        String name = extractViewIdName(viewId);
        if (name.isEmpty()) {
            return 0;
        }
        for (String ignored : POPUP_IGNORE_ID_PREFIXES_OR_WORDS) {
            if (name.contains(ignored)) {
                return 0;
            }
        }
        for (String exact : EXACT_POPUP_CLOSE_IDS) {
            if (name.equals(exact)) {
                return 30;
            }
        }
        for (String generic : GENERIC_POPUP_CLOSE_IDS) {
            if (name.contains(generic)) {
                return 20;
            }
        }
        return 0;
    }

    private static boolean isPopupCloseLabel(String raw) {
        if (raw == null) {
            return true;
        }
        String s = normalize(raw);
        if (s.isEmpty()) {
            return true;
        }
        if (isCrossSymbol(s)) {
            return true;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        return s.equals("关闭") || s.equals("關閉") || s.equals("关闭广告") || s.equals("關閉廣告")
                || lower.equals("close") || lower.equals("closead");
    }

    /**
     * Rule P3（仅脉脉）：包含“广告”标记或 adMarkTv/ad_tag 的弹窗容器，找内部小关闭按钮。
     */
    private static MatchResult findMaimaiAdMarkedClose(AccessibilityNodeInfo root, int screenWidth, int screenHeight) {
        ArrayDeque<NodeDepth> queue = new ArrayDeque<>();
        queue.add(new NodeDepth(root, 0));
        int visited = 0;
        AccessibilityNodeInfo adMarkNode = null;
        while (!queue.isEmpty() && visited < MAX_NODES) {
            NodeDepth cur = queue.poll();
            visited++;
            AccessibilityNodeInfo n = cur.node;
            if (n.isVisibleToUser()) {
                String t = asText(n.getText());
                String d = asText(n.getContentDescription());
                String idName = extractViewIdName(n.getViewIdResourceName());
                boolean isAdText = "广告".equals(normalizeIfNonNull(t)) || "廣告".equals(normalizeIfNonNull(t))
                        || "广告".equals(normalizeIfNonNull(d)) || "廣告".equals(normalizeIfNonNull(d));
                boolean isAdId = idName.contains("admark") || idName.contains("ad_mark") || idName.equals("adshow_mark");
                if ((isAdText || isAdId) && !hasScrollableAncestor(n, 10) && !hasBlockedFeatureContext(n)) {
                    adMarkNode = n;
                    break;
                }
            }
            if (cur.depth >= MAX_DEPTH) {
                continue;
            }
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null && ch.isVisibleToUser()) {
                    queue.add(new NodeDepth(ch, cur.depth + 1));
                }
            }
        }
        if (adMarkNode == null) {
            return null;
        }
        // 在广告标记向上 4 层非滚动容器内寻找紧凑关闭图标
        AccessibilityNodeInfo scope = adMarkNode;
        for (int up = 0; up < 4 && scope.getParent() != null; up++) {
            AccessibilityNodeInfo p = scope.getParent();
            if (isScrollableNode(p)) {
                break;
            }
            Rect pb = new Rect();
            p.getBoundsInScreen(pb);
            if (pb.width() >= screenWidth && pb.height() >= screenHeight) {
                scope = p;
                break;
            }
            scope = p;
        }
        AccessibilityNodeInfo closeBtn = findCompactCloseIconInSubtree(scope, screenWidth, screenHeight, 80);
        return closeBtn == null ? null : new MatchResult(closeBtn, true, "POPUP_AD_MARK");
    }

    /**
     * Rule P2（仅脉脉）：贴近边缘、非滚动容器内的悬浮小弹窗结构识别。
     */
    private static MatchResult findMaimaiFloatingPopupClose(AccessibilityNodeInfo root, int screenWidth, int screenHeight) {
        ArrayDeque<NodeDepth> queue = new ArrayDeque<>();
        queue.add(new NodeDepth(root, 0));
        int visited = 0;
        while (!queue.isEmpty() && visited < MAX_NODES) {
            NodeDepth cur = queue.poll();
            visited++;
            AccessibilityNodeInfo node = cur.node;
            if (cur.depth >= 1 && node.isVisibleToUser() && node.getChildCount() >= 2 && node.getChildCount() <= 5) {
                Rect cb = new Rect();
                node.getBoundsInScreen(cb);
                int cx = cb.centerX();
                int cy = cb.centerY();
                boolean nearEdge = cx > screenWidth * 0.72f || cy > screenHeight * 0.68f;
                boolean outsideTopAndBottomBars = cy >= screenHeight * 0.12f && cy <= screenHeight * 0.90f;
                boolean compactContainer = cb.width() > 0 && cb.height() > 0
                        && cb.width() <= screenWidth * 0.30f && cb.height() <= screenHeight * 0.22f;
                if (nearEdge && outsideTopAndBottomBars && compactContainer
                        && !isScrollableNode(node)
                        && !hasScrollableAncestor(node, 10)
                        && !hasBlockedFeatureContext(node)) {
                    AccessibilityNodeInfo closeChild = matchFloatingFabPair(node, screenWidth, screenHeight);
                    if (closeChild != null) {
                        return new MatchResult(closeChild, true, "POPUP_FLOAT_STRUCT");
                    }
                }
            }
            if (cur.depth >= MAX_DEPTH) {
                continue;
            }
            for (int i = node.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo ch = node.getChild(i);
                if (ch != null && ch.isVisibleToUser()) {
                    queue.add(new NodeDepth(ch, cur.depth + 1));
                }
            }
        }
        return null;
    }

    private static AccessibilityNodeInfo matchFloatingFabPair(AccessibilityNodeInfo container,
                                                              int screenWidth, int screenHeight) {
        List<AccessibilityNodeInfo> leaves = new ArrayList<>();
        collectVisibleChildren(container, leaves, 3, 12);
        AccessibilityNodeInfo closeCandidate = null;
        long closeArea = Long.MAX_VALUE;
        long largestSiblingArea = 0;
        for (AccessibilityNodeInfo leaf : leaves) {
            if (leaf == container || !leaf.isVisibleToUser() || !leaf.isEnabled()) {
                continue;
            }
            String text = asText(leaf.getText());
            String desc = asText(leaf.getContentDescription());
            if (containsBlockedWord(text) || containsBlockedWord(desc)) {
                return null;
            }
            String idName = extractViewIdName(leaf.getViewIdResourceName());
            for (String ignored : POPUP_IGNORE_ID_PREFIXES_OR_WORDS) {
                if (idName.contains(ignored)) {
                    return null;
                }
            }
            String normText = normalizeIfNonNull(text);
            String normDesc = normalizeIfNonNull(desc);
            if (normText.contains("发布") || normText.contains("发帖") || normText.contains("动态")
                    || normDesc.contains("发布") || normDesc.contains("发帖")) {
                return null;
            }
            Rect b = new Rect();
            leaf.getBoundsInScreen(b);
            if (b.width() <= 0 || b.height() <= 0) {
                continue;
            }
            long area = (long) b.width() * b.height();
            if (area > largestSiblingArea) {
                largestSiblingArea = area;
            }
            boolean isCloseSized = b.width() <= screenWidth * 0.09f && b.height() <= screenHeight * 0.05f;
            float ratio = b.width() >= b.height() ? (float) b.width() / b.height() : (float) b.height() / b.width();
            String cls = leaf.getClassName() != null ? leaf.getClassName().toString() : "";
            boolean isIconClass = cls.endsWith("ImageView") || cls.endsWith("ImageButton") || cls.endsWith("TextView");
            if (isCloseSized && ratio <= 2.2f && isIconClass && isPopupCloseLabel(text) && isPopupCloseLabel(desc)) {
                if (area < closeArea) {
                    closeArea = area;
                    closeCandidate = leaf;
                }
            }
        }
        if (closeCandidate != null && largestSiblingArea >= closeArea * 2L) {
            return closeCandidate;
        }
        return null;
    }

    private static AccessibilityNodeInfo findCompactCloseIconInSubtree(AccessibilityNodeInfo scope,
                                                                       int screenWidth, int screenHeight,
                                                                       int maxVisited) {
        ArrayDeque<NodeDepth> queue = new ArrayDeque<>();
        queue.add(new NodeDepth(scope, 0));
        int visited = 0;
        AccessibilityNodeInfo best = null;
        int bestScore = 0;
        while (!queue.isEmpty() && visited < maxVisited) {
            NodeDepth cur = queue.poll();
            visited++;
            AccessibilityNodeInfo n = cur.node;
            if (cur.depth > 0 && n.isVisibleToUser() && n.isEnabled()) {
                String text = asText(n.getText());
                String desc = asText(n.getContentDescription());
                String idName = extractViewIdName(n.getViewIdResourceName());
                if (!containsBlockedWord(text) && !containsBlockedWord(desc) && !isIgnoredPopupId(idName)) {
                    Rect b = new Rect();
                    n.getBoundsInScreen(b);
                    boolean compact = b.width() > 0 && b.height() > 0
                            && b.width() <= screenWidth * 0.12f && b.height() <= screenHeight * 0.06f;
                    if (compact && isPopupCloseLabel(text) && isPopupCloseLabel(desc)) {
                        String cls = n.getClassName() != null ? n.getClassName().toString() : "";
                        int score = 0;
                        if (idName.contains("close")) {
                            score += 20;
                        }
                        if (cls.endsWith("ImageView") || cls.endsWith("ImageButton")) {
                            score += 10;
                        }
                        if (n.isClickable()) {
                            score += 5;
                        }
                        if (score > bestScore && score >= 15) {
                            bestScore = score;
                            best = n;
                        }
                    }
                }
            }
            if (cur.depth >= 8) {
                continue;
            }
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo ch = n.getChild(i);
                if (ch != null && ch.isVisibleToUser()) {
                    queue.add(new NodeDepth(ch, cur.depth + 1));
                }
            }
        }
        return best;
    }

    private static boolean isIgnoredPopupId(String idName) {
        for (String ignored : POPUP_IGNORE_ID_PREFIXES_OR_WORDS) {
            if (idName.contains(ignored)) {
                return true;
            }
        }
        return false;
    }

    private static void collectVisibleChildren(AccessibilityNodeInfo node, List<AccessibilityNodeInfo> out,
                                               int maxDepth, int maxItems) {
        if (node == null || maxDepth < 0 || out.size() >= maxItems) {
            return;
        }
        for (int i = 0; i < node.getChildCount() && out.size() < maxItems; i++) {
            AccessibilityNodeInfo ch = node.getChild(i);
            if (ch != null && ch.isVisibleToUser()) {
                out.add(ch);
                collectVisibleChildren(ch, out, maxDepth - 1, maxItems);
            }
        }
    }

    private static boolean isScrollableNode(AccessibilityNodeInfo node) {
        if (node == null) {
            return false;
        }
        if (node.isScrollable()) {
            return true;
        }
        String cls = node.getClassName() != null ? node.getClassName().toString() : "";
        return cls.contains("RecyclerView") || cls.contains("ListView")
                || cls.contains("ScrollView") || cls.contains("GridView")
                || cls.contains("WebView") || cls.contains("ViewPager");
    }

    private static boolean hasScrollableAncestor(AccessibilityNodeInfo node, int maxDepth) {
        AccessibilityNodeInfo cur = node != null ? node.getParent() : null;
        for (int i = 0; i < maxDepth && cur != null; i++) {
            if (isScrollableNode(cur)) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }

    private static boolean hasBlockedFeatureContext(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int i = 0; i < 6 && cur != null; i++) {
            String idName = extractViewIdName(cur.getViewIdResourceName());
            if (isIgnoredPopupId(idName) || idName.contains("bottom_nav") || idName.contains("tab_bar")) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }

    private static String normalizeIfNonNull(String raw) {
        return raw == null ? "" : normalize(raw);
    }

    private static boolean hasClickableAncestor(AccessibilityNodeInfo node, int maxDepth) {
        AccessibilityNodeInfo cur = node.getParent();
        for (int i = 0; i < maxDepth && cur != null; i++) {
            if (cur.isClickable() && cur.isEnabled()) {
                return true;
            }
            cur = cur.getParent();
        }
        return false;
    }

    /** 去掉空白与分隔符、全角转半角，便于统一判定。 */
    private static String normalize(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == ' ' || ch == '\u3000' || ch == '\t' || ch == '\n' || ch == '\r'
                    || ch == '|' || ch == '｜' || ch == '·' || ch == '•'
                    || ch == '(' || ch == ')' || ch == '（' || ch == '）'
                    || ch == '>' || ch == '<' || ch == '›' || ch == '»' || ch == '/') {
                continue;
            }
            if (ch >= '０' && ch <= '９') {
                ch = (char) (ch - '０' + '0');
            }
            sb.append(ch);
        }
        return sb.toString().trim();
    }

    private static String asText(CharSequence cs) {
        return cs == null ? null : cs.toString();
    }

    private static final class NodeDepth {
        final AccessibilityNodeInfo node;
        final int depth;

        NodeDepth(AccessibilityNodeInfo node, int depth) {
            this.node = node;
            this.depth = depth;
        }
    }

    private static final class Candidate {
        AccessibilityNodeInfo node;
        int score;
        int labelScore;
        int corner;
    }
}
