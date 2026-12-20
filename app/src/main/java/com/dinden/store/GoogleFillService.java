package com.dinden.store;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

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

    static void start(String i, String p) {
        id = i; pw = p; stage = 1; startedAt = System.currentTimeMillis();
    }

    static void clear() {
        stage = 0; id = null; pw = null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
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
