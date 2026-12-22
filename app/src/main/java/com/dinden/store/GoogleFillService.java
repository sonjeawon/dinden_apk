package com.dinden.store;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.net.Uri;
import java.util.ArrayDeque;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * 구글 로그인 화면(com.google.android.gms)에서만 동작.
 * 앱에 적은 아이디 → [다음], 비밀번호 → [다음] 까지 대신 하고, 끝나면 적어 둔 값을 지운다.
 * [다음]이 안 눌리면 화면이 넘어갈 때까지 몇 번 더 누른다 (버튼 누르기 → 그 자리 터치 → 엔터).
 */
public class GoogleFillService extends AccessibilityService {

    // 0 = 할 일 없음, 1 = 아이디 넣을 차례, 2 = 비밀번호 넣을 차례
    static volatile int stage = 0;
    static volatile String id, pw;
    static volatile long startedAt;
    static final long LIMIT_MS = 5 * 60_000;

    final Handler h = new Handler(Looper.getMainLooper());
    long lastAction;
    int retry;          // [다음] 다시 누른 횟수
    int retryFor;       // 어느 화면에서 누르는 중인지 (1 = 아이디, 2 = 비밀번호)

    // 비밀번호를 넣은 뒤 3분 동안: [동의], 복구 정보 화면 [취소], [건너뛰기] 를 눌러 줌
    static volatile long postUntil;
    static final long POST_MS = 3 * 60_000;
    long lastPost;

    void handlePost() {
        long now = System.currentTimeMillis();
        if (now > postUntil || now - lastPost < 1500 || now - lastAction < 1500) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        AccessibilityNodeInfo btn = findExact(root, "동의", "I agree", "건너뛰기", "Skip");
        if (btn == null && (!root.findAccessibilityNodeInfosByText("복구").isEmpty()
                || !root.findAccessibilityNodeInfosByText("recovery").isEmpty())) {
            btn = findExact(root, "취소", "Cancel");
        }
        if (btn == null) return;
        lastPost = now;
        AccessibilityNodeInfo c = btn;
        while (c != null && !c.isClickable()) c = c.getParent();
        if (c == null || !c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Rect r = new Rect();
            btn.getBoundsInScreen(r);
            if (r.width() > 0) tap(r.centerX(), r.centerY());
        }
    }

    static void start(String i, String p) {
        id = i; pw = p; stage = 1; startedAt = System.currentTimeMillis();
    }

    static void clear() {
        stage = 0; id = null; pw = null;
    }

    // ── 플레이스토어 자동 설치 ─────────────────────
    static final ArrayDeque<String> storeQueue = new ArrayDeque<>();
    static volatile String storeCurrent;
    static volatile boolean storeStartPending;
    long storeOpenedAt, storeClickedAt;
    int storeClicks;

    /** 이 패키지들의 플레이스토어 화면을 차례로 열고 [설치]를 누름 */
    static void storeInstall(String... pkgs) {
        synchronized (storeQueue) {
            storeQueue.clear();
            storeCurrent = null;
            for (String p : pkgs) storeQueue.add(p);
        }
        storeStartPending = true;
    }

    @Override
    public void onDestroy() {
        if (self == this) self = null;
        super.onDestroy();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        self = this;
        h.post(this::storeTick);
    }

    void openStore(String pkg) {
        storeCurrent = pkg;
        storeOpenedAt = System.currentTimeMillis();
        storeClickedAt = 0;
        storeClicks = 0;
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg));
        i.setPackage("com.android.vending");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try { startActivity(i); } catch (Exception ex) { storeCurrent = null; }
    }

    void storeNext() {
        String n;
        synchronized (storeQueue) { n = storeQueue.poll(); }
        storeCurrent = null;
        if (n != null) h.postDelayed(() -> openStore(n), 1500);
    }

    static boolean same(CharSequence t, String label) {
        return t != null && t.toString().trim().equalsIgnoreCase(label);
    }

    /** 글자나 설명이 정확히 같은 버튼 중 화면에서 가장 위에 있는 것 */
    static AccessibilityNodeInfo findExact(AccessibilityNodeInfo root, String... labels) {
        AccessibilityNodeInfo best = null;
        int bestTop = Integer.MAX_VALUE;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
            if (!n.isVisibleToUser()) continue;
            for (String label : labels) {
                if (!same(n.getText(), label) && !same(n.getContentDescription(), label)) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.width() > 0 && r.height() > 0 && r.top < bestTop) { best = n; bestTop = r.top; }
            }
        }
        return best;
    }

    AccessibilityNodeInfo storeRoot() {
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null && "com.android.vending".contentEquals(r.getPackageName())) return r;
        }
        return null;
    }

    boolean isInstalled(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; }
        catch (Exception e) { return false; }
    }

    /** 1초마다: 열 차례면 열고, 플레이스토어 화면이면 [설치]를 누르고, 설치가 시작되면 다음 앱으로 */
    void storeTick() {
        h.postDelayed(this::storeTick, 1000);
        if (storeStartPending && storeCurrent == null) { storeStartPending = false; storeNext(); return; }
        storeStartPending = false;
        String cur = storeCurrent;
        if (cur == null) return;
        long now = System.currentTimeMillis();
        if (now - storeOpenedAt > 90_000) { storeNext(); return; }   // 90초 안에 안 되면 다음
        if (now - storeOpenedAt < 1500) return;                      // 이전 화면을 잘못 읽지 않게
        if (isInstalled(cur)) { storeNext(); return; }               // 이미 깔려 있음
        AccessibilityNodeInfo root = storeRoot();
        if (root == null) return;

        // 이 나라 플레이스토어에서 못 받는 앱 → 다음 앱
        if (!root.findAccessibilityNodeInfosByText("국가에서 사용할 수 없는").isEmpty()
                || !root.findAccessibilityNodeInfosByText("isn't available in your country").isEmpty()) {
            storeNext();
            return;
        }
        // 누른 뒤 [취소]가 보이면 받는 중 → 다음 앱
        if (storeClicks > 0 && findExact(root, "취소", "Cancel") != null) { storeNext(); return; }
        if (now - storeClickedAt < 4000) return;
        AccessibilityNodeInfo btn = findExact(root, "설치", "Install");
        if (btn == null) {
            if (storeClicks > 0) storeNext();                        // 눌러서 버튼이 바뀜
            return;
        }
        // 버튼 누르기와 그 자리 터치를 번갈아 시도
        AccessibilityNodeInfo c = btn;
        while (c != null && !c.isClickable()) c = c.getParent();
        boolean ok = storeClicks % 2 == 0 && c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        if (!ok) {
            Rect r = new Rect();
            btn.getBoundsInScreen(r);
            tap(r.centerX(), r.centerY());
        }
        storeClicks++;
        storeClickedAt = now;
    }

    // ── 재난문자 끄기: 설정 화면에서 긴급재난·안전안내 스위치만 끔 (위급재난은 건드리지 않음) ──
    static final String[] ALERT_WORDS = {"긴급재난", "긴급 재난", "안전안내", "안전 안내", "실종"};
    static final String[] ALERT_SKIP = {"위급", "진동", "소리", "음성", "다시 알림"};

    static boolean alertsOff(String pkg, java.util.function.Consumer<String> done) {
        GoogleFillService g = self;
        if (g == null) return false;
        android.accessibilityservice.AccessibilityServiceInfo info = g.getServiceInfo();
        if (info == null) return false;
        String[] before = info.packageNames;
        List<String> pk = new ArrayList<>();
        if (before != null) pk.addAll(java.util.Arrays.asList(before));
        pk.add(pkg);
        info.packageNames = pk.toArray(new String[0]);
        g.setServiceInfo(info);
        g.h.postDelayed(() -> g.alertStep(pkg, new ArrayList<>(), new ArrayList<>(), new int[3], r -> {
            android.accessibilityservice.AccessibilityServiceInfo i2 = g.getServiceInfo();
            if (i2 != null) { i2.packageNames = before; g.setServiceInfo(i2); }
            done.accept(r);
        }), 2000);
        return true;
    }

    /** cnt: 0 = 화면 기다린 횟수, 1 = 스크롤 횟수, 2 = 재난문자 스위치를 본 횟수 */
    void alertStep(String pkg, List<String> clicked, List<String> failed, int[] cnt, java.util.function.Consumer<String> done) {
        AccessibilityNodeInfo root = null;
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && r.getPackageName() != null && pkg.contentEquals(r.getPackageName())) { root = r; break; }
        }
        if (root == null) {
            if (++cnt[0] > 6) { done.accept("❌ 재난문자 설정 화면이 열리지 않았습니다"); return; }
            h.postDelayed(() -> alertStep(pkg, clicked, failed, cnt, done), 1000);
            return;
        }
        List<AccessibilityNodeInfo> sw = new ArrayList<>();
        collectChecks(root, sw);
        for (AccessibilityNodeInfo n : sw) {
            String label = rowLabel(n);
            if (!hasAny(label, ALERT_WORDS) || hasAny(label, ALERT_SKIP)) continue;
            cnt[2]++;
            if (!n.isChecked() || failed.contains(label)) continue;
            if (clicked.contains(label)) { failed.add(label); continue; }   // 눌렀는데도 켜져 있음
            clicked.add(label);
            AccessibilityNodeInfo c = n;
            while (c != null && !c.isClickable()) c = c.getParent();
            if (c == null || !c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                tap(r.centerX(), r.centerY());
            }
            h.postDelayed(() -> alertStep(pkg, clicked, failed, cnt, done), 1200);
            return;
        }
        AccessibilityNodeInfo sc = findScroll(root);
        if (cnt[1] < 5 && sc != null && sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
            cnt[1]++;
            h.postDelayed(() -> alertStep(pkg, clicked, failed, cnt, done), 1000);
            return;
        }
        if (cnt[2] == 0) done.accept("❌ 재난문자 스위치를 찾지 못했습니다. 이 화면을 찍어 주세요");
        else if (!failed.isEmpty()) done.accept("❌ 안 꺼진 항목: " + String.join(", ", failed));
        else if (clicked.isEmpty()) done.accept("✅ 재난문자가 이미 꺼져 있습니다");
        else done.accept("✅ 재난문자 끔: " + String.join(", ", clicked));
    }

    static boolean hasAny(String s, String[] words) {
        for (String w : words) if (s.contains(w)) return true;
        return false;
    }

    static void collectChecks(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out) {
        if (n == null) return;
        if (n.isCheckable() && n.isVisibleToUser()) { out.add(n); return; }
        for (int i = 0; i < n.getChildCount(); i++) collectChecks(n.getChild(i), out);
    }

    static AccessibilityNodeInfo findScroll(AccessibilityNodeInfo n) {
        if (n == null) return null;
        if (n.isScrollable()) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findScroll(n.getChild(i));
            if (r != null) return r;
        }
        return null;
    }

    static void collectText(AccessibilityNodeInfo n, List<String> out) {
        if (n == null) return;
        CharSequence t = n.getText() != null && n.getText().length() > 0 ? n.getText() : n.getContentDescription();
        if (t != null && t.toString().trim().length() > 0) out.add(t.toString().trim());
        for (int i = 0; i < n.getChildCount(); i++) collectText(n.getChild(i), out);
    }

    /** 스위치가 있는 줄의 제목. 다른 스위치까지 섞이는 범위로는 올라가지 않음 */
    static String rowLabel(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo c = n;
        for (int up = 0; c != null && up < 5; up++, c = c.getParent()) {
            List<AccessibilityNodeInfo> sw = new ArrayList<>();
            collectChecks(c, sw);
            if (sw.size() > 1) break;
            List<String> t = new ArrayList<>();
            collectText(c, t);
            for (String x : t) if (hasAny(x, ALERT_WORDS) || x.contains("위급")) return x.split("\\n")[0];
        }
        return "";
    }

    // ── 빠른 설정 버튼 대신 누르기 (위치, NFC, 절전 모드) ──
    static GoogleFillService self;
    static java.util.function.Consumer<String> tileResult;

    /** wants: {버튼 이름들(|로 여러 이름), "on"/"off"} */
    static boolean setTiles(String[][] wants, java.util.function.Consumer<String> done) {
        if (self == null) return false;
        tileResult = done;
        self.h.post(() -> self.runTiles(wants));
        return true;
    }

    void runTiles(String[][] wants) {
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
        h.postDelayed(() -> tileStep(wants, 0, new StringBuilder(), 0), 1200);
    }

    void tileStep(String[][] wants, int i, StringBuilder out, int tries) {
        if (i >= wants.length) {
            performGlobalAction(GLOBAL_ACTION_BACK);
            h.postDelayed(() -> performGlobalAction(GLOBAL_ACTION_BACK), 400);
            if (tileResult != null) tileResult.accept(out.toString().trim());
            return;
        }
        String[] names = wants[i][0].split("\\|");
        boolean wantOn = "on".equals(wants[i][1]);
        AccessibilityNodeInfo tile = null;
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo r = w.getRoot();
            if (r == null) continue;
            tile = findTile(r, names);
            if (tile != null) break;
        }
        String label = names[0] + (wantOn ? " 켜기" : " 끄기");
        if (tile == null) {
            if (tries < 2) { h.postDelayed(() -> tileStep(wants, i, out, tries + 1), 800); return; }
            out.append(" ❌").append(label).append("(버튼 없음)");
            tileStep(wants, i + 1, out, 0);
            return;
        }
        Boolean on = tileState(tile);
        if (on == null) {
            out.append(" ❌").append(label).append("(상태 모름)");
        } else if (on == wantOn) {
            out.append(" ✅").append(label);
        } else {
            tile.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            out.append(" ✅").append(label);
        }
        h.postDelayed(() -> tileStep(wants, i + 1, out, 0), 900);
    }

    static AccessibilityNodeInfo findTile(AccessibilityNodeInfo root, String[] names) {
        for (String n : names) {
            for (AccessibilityNodeInfo x : root.findAccessibilityNodeInfosByText(n)) {
                CharSequence t = x.getText() != null ? x.getText() : x.getContentDescription();
                if (t == null) continue;
                String ts = t.toString().replace("\n", " ").trim();
                if (!(ts.equalsIgnoreCase(n) || ts.startsWith(n + ",") || ts.startsWith(n + " "))) continue;
                AccessibilityNodeInfo c = x;
                while (c != null && !c.isClickable()) c = c.getParent();
                if (c != null) return c;
            }
        }
        return null;
    }

    /** 버튼이 켜져 있는지: 체크 상태 → 상태 설명 → 설명 글자 순으로 확인. 모르면 null */
    static Boolean tileState(AccessibilityNodeInfo n) {
        if (n.isCheckable()) return n.isChecked();
        StringBuilder sb = new StringBuilder();
        if (Build.VERSION.SDK_INT >= 30 && n.getStateDescription() != null) sb.append(n.getStateDescription()).append(' ');
        if (n.getContentDescription() != null) sb.append(n.getContentDescription()).append(' ');
        for (int k = 0; k < n.getChildCount(); k++) {
            AccessibilityNodeInfo c = n.getChild(k);
            if (c == null) continue;
            if (c.isCheckable()) return c.isChecked();
            if (Build.VERSION.SDK_INT >= 30 && c.getStateDescription() != null) sb.append(c.getStateDescription()).append(' ');
            if (c.getContentDescription() != null) sb.append(c.getContentDescription()).append(' ');
        }
        String s = sb.toString();
        if (s.contains("꺼짐") || s.contains("사용 안 함") || s.contains("Off") || s.contains("off")) return false;
        if (s.contains("켜짐") || s.contains("사용 중") || s.contains("On") || s.contains(" on")) return true;
        return null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getPackageName() != null && "com.android.vending".contentEquals(e.getPackageName())) return;
        if (e.getPackageName() != null && "com.android.systemui".contentEquals(e.getPackageName())) return;
        if (System.currentTimeMillis() < postUntil && stage == 0 && retryFor == 0) { handlePost(); return; }
        if (stage == 0 && retryFor == 0) return;
        if (System.currentTimeMillis() - startedAt > LIMIT_MS) { clear(); retryFor = 0; return; }
        if (System.currentTimeMillis() - lastAction < 1200) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;

        AccessibilityNodeInfo[] boxes = findBoxes(root);
        AccessibilityNodeInfo idBox = boxes[0], pwBox = boxes[1];

        if (stage == 1 && pwBox == null && idBox != null) {
            if (setText(idBox, id)) {
                lastAction = System.currentTimeMillis();
                stage = 2;
                startNextLoop(1);
            }
        } else if (pwBox != null && stage >= 1) {
            if (setText(pwBox, pw)) {
                lastAction = System.currentTimeMillis();
                clear();
                postUntil = System.currentTimeMillis() + POST_MS;
                startNextLoop(2);
            }
        }
    }

    static AccessibilityNodeInfo[] findBoxes(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEdits(root, edits);
        AccessibilityNodeInfo pwBox = null, idBox = null;
        for (AccessibilityNodeInfo n : edits) {
            if (n.isPassword()) { if (pwBox == null) pwBox = n; }
            else if (idBox == null) idBox = n;
        }
        return new AccessibilityNodeInfo[]{idBox, pwBox};
    }

    /** 입력한 뒤 [다음]을 누르고, 그 화면이 그대로면 1.5초마다 다시 누름 (최대 5번) */
    void startNextLoop(int which) {
        retryFor = which;
        retry = 0;
        h.removeCallbacksAndMessages(null);
        h.postDelayed(this::nextTick, 700);
    }

    void nextTick() {
        if (retryFor == 0) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            AccessibilityNodeInfo[] b = findBoxes(root);
            boolean stillHere = retryFor == 1 ? (b[1] == null && b[0] != null) : (b[1] != null);
            if (!stillHere && retry > 0) { retryFor = 0; return; }   // 다음 화면으로 넘어감
            pressNext(root, retryFor == 1 ? b[0] : b[1], retry);
        }
        retry++;
        if (retry >= 5) { retryFor = 0; return; }
        h.postDelayed(this::nextTick, 1500);
    }

    static void collectEdits(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out) {
        if (n == null) return;
        if (n.isEditable() && n.isVisibleToUser()) out.add(n);
        for (int i = 0; i < n.getChildCount(); i++) collectEdits(n.getChild(i), out);
    }

    static boolean setText(AccessibilityNodeInfo n, String text) {
        if (text == null) return false;
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Bundle b = new Bundle();
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
    }

    static AccessibilityNodeInfo findNext(AccessibilityNodeInfo root) {
        for (String label : new String[]{"다음", "Next"}) {
            for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText(label)) {
                CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
                if (t != null && t.toString().trim().equalsIgnoreCase(label)) return n;
            }
        }
        return null;
    }

    /** 0번째: 버튼 누르기, 1번째: 버튼 자리 터치, 그 다음: 엔터 → 다시 처음부터 */
    void pressNext(AccessibilityNodeInfo root, AccessibilityNodeInfo box, int attempt) {
        AccessibilityNodeInfo btn = findNext(root);
        int way = attempt % 3;
        if (way == 0 && btn != null) {
            AccessibilityNodeInfo c = btn;
            while (c != null && !c.isClickable()) c = c.getParent();
            if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
            way = 1;
        }
        if (way == 1 && btn != null) {
            Rect r = new Rect();
            btn.getBoundsInScreen(r);
            if (r.width() > 0 && r.height() > 0) { tap(r.centerX(), r.centerY()); return; }
        }
        if (box != null && Build.VERSION.SDK_INT >= 30) {
            box.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        }
    }

    void tap(int x, int y) {
        Path p = new Path();
        p.moveTo(x, y);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build();
        dispatchGesture(g, null, null);
    }

    @Override
    public void onInterrupt() { }
}
