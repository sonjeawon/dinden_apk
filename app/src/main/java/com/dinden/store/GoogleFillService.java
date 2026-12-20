package com.dinden.store;

import android.accessibilityservice.AccessibilityService;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * 구글 로그인 화면(com.google.android.gms)에서만 동작.
 * 앱에 적은 아이디 → [다음], 비밀번호 → [다음] 까지만 대신 입력하고, 끝나면 적어 둔 값을 지운다.
 * 2단계 인증·로봇 확인·약관 화면 같은 나머지는 사람이 직접 한다.
 */
public class GoogleFillService extends AccessibilityService {

    // 0 = 할 일 없음, 1 = 아이디 넣을 차례, 2 = 비밀번호 넣을 차례
    static volatile int stage = 0;
    static volatile String id, pw;
    static volatile long startedAt;
    static final long LIMIT_MS = 5 * 60_000;   // 5분 안에 못 끝내면 지우고 멈춤
    long lastAction;

    static void start(String i, String p) {
        id = i; pw = p; stage = 1; startedAt = System.currentTimeMillis();
    }

    static void clear() {
        stage = 0; id = null; pw = null;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (stage == 0) return;
        if (System.currentTimeMillis() - startedAt > LIMIT_MS) { clear(); return; }
        if (System.currentTimeMillis() - lastAction < 1200) return;   // 같은 화면에 두 번 넣지 않게
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        List<AccessibilityNodeInfo> edits = new ArrayList<>();
        collectEdits(root, edits);
        if (edits.isEmpty()) return;

        AccessibilityNodeInfo pwBox = null, idBox = null;
        for (AccessibilityNodeInfo n : edits) {
            if (n.isPassword()) { if (pwBox == null) pwBox = n; }
            else if (idBox == null) idBox = n;
        }

        if (stage == 1 && pwBox == null && idBox != null) {
            if (setText(idBox, id)) {
                lastAction = System.currentTimeMillis();
                stage = 2;
                clickNext(root);
            }
        } else if (pwBox != null && (stage == 2 || stage == 1)) {
            if (setText(pwBox, pw)) {
                lastAction = System.currentTimeMillis();
                clickNext(root);
                clear();
            }
        }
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

    static void clickNext(AccessibilityNodeInfo root) {
        for (String label : new String[]{"다음", "Next"}) {
            List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByText(label);
            for (AccessibilityNodeInfo n : found) {
                CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
                if (t == null || !t.toString().trim().equalsIgnoreCase(label)) continue;
                AccessibilityNodeInfo c = n;
                while (c != null && !c.isClickable()) c = c.getParent();
                if (c != null && c.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
            }
        }
    }

    @Override
    public void onInterrupt() { }
}
