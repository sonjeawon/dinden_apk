package com.dinden.store;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.text.InputType;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 딘덴 앱모음: 공개 저장소 릴리스에 올린 APK(.apk) 와 분할 앱 묶음(.zip / .apks / .xapk) 을
 * 목록으로 보여 주고, 누르면 받아서 바로 설치한다. [모두 설치] 는 차례대로 하나씩 설치한다.
 */
public class MainActivity extends Activity {

    // 이 저장소들의 릴리스에 올린 파일을 모두 모아서 보여 줌 (한 곳이 없거나 실패해도 나머지는 보임)
    static final String[] REPOS = {"sonjeawon/dinden_apk", "yutyubpeumi13-cmyk/dinden_apk"};
    static final String ACTION = "com.dinden.store.INSTALL_RESULT";
    // 목록에서 뺄 파일 (이름에 이 글자가 들어 있으면 안 보임)
    static final String[] HIDE = {"dinden_store", "snapnews", "snap_news", "스냅뉴스", "스냅", "dinden_tiktok_slow", "slow"};
    // 결과가 이 시간 안에 안 오면 멈춘 것으로 보고 다음으로 넘어감
    static final long RESULT_TIMEOUT_MS = 120_000;

    // 깃허브는 한글 파일 이름을 지워 버려서, 영어 파일 이름 → 앱에 보일 한글 이름으로 바꿔 줌
    static final String[][] NAMES = {
            {"storage", "저장소"},
            {"radar", "레이더"},
            {"fastnews", "빠른뉴스"},
            {"localnews", "로컬뉴스"},
            {"hyunjinews", "현지뉴스"},
            {"breaking", "긴급속보"},
            {"zipnews", "Zip News"},
            {"x_new", "X 신규"},
            {"dinden_tiktok_slow", "딘덴 느린버전"},
            {"dinden_tiktok", "딘덴 일반버전"},
            {"adbkeyboard", "ADB 키보드"},
    };

    // 파일 이름 → 패키지 이름 (설치됐는지 확인용). 모르는 파일은 앱모음으로 설치하면 자동으로 기억함
    static final String[][] PKGS = {
            {"storage", "com.chumon.app"},
            {"radar", "com.dinden.radar"},
            {"fastnews", "com.fastnews.korea"},
            {"localnews", "com.local.news.plus"},
            {"breaking", "ma.safe.bn"},
            {"x_new", "com.example.randomtools"},
            {"dinden_tiktok_slow", "com.dinden.tiktokslow"},
            {"dinden_tiktok", "com.dinden.tiktokauto"},
            {"adbkeyboard", "com.android.adbkeyboard"},
    };

    String pkgOf(Item it) {
        String low = it.file.toLowerCase(Locale.ROOT);
        String learned = getSharedPreferences("pkg", MODE_PRIVATE).getString(low, null);
        if (learned != null) return learned;
        for (String[] n : PKGS) if (low.startsWith(n[0])) return n[1];
        return null;
    }

    boolean installed(Item it) {
        String p = pkgOf(it);
        if (p == null) return false;
        try { getPackageManager().getPackageInfo(p, 0); return true; }
        catch (Exception e) { return false; }
    }

    /** 목록의 설치됨 표시 다시 그리기 */
    void refreshInstalled() {
        for (Item it : items) {
            if (it.btn == null || it == current || queue.contains(it)) continue;
            if (installed(it)) {
                it.btn.setText("설치됨");
                it.state.setText("✅ 설치됨 (누르면 다시 설치)");
                it.state.setVisibility(TextView.VISIBLE);
                it.bar.setVisibility(ProgressBar.GONE);
            } else if ("설치됨".contentEquals(it.btn.getText())) {
                it.btn.setText("설치");
                it.state.setVisibility(TextView.GONE);
            }
        }
    }

    static String niceName(String base) {
        String low = base.toLowerCase(Locale.ROOT);
        for (String[] n : NAMES) if (low.startsWith(n[0])) return n[1];
        return base;
    }

    static class Item {
        String file, title, url;
        long size;
        TextView state;
        ProgressBar bar;
        Button btn;
    }

    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService pool = Executors.newSingleThreadExecutor();
    final ArrayDeque<Item> queue = new ArrayDeque<>();
    final List<Item> items = new ArrayList<>();
    LinearLayout list;
    TextView status;
    Button allBtn;

    Item current;               // 지금 설치 중인 앱 (없으면 null)
    int currentSession = -1;
    Intent pendingConfirm;      // 아직 [설치]를 안 누른 설치 확인 화면
    final Runnable timeout = () -> {
        if (current != null) finish(current, false, "응답이 없어 건너뜀 (다시 눌러 주세요)");
    };

    final BroadcastReceiver resultReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            int sid = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
            if (current == null || (sid != -1 && sid != currentSession)) return;
            int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    pendingConfirm = confirm;
                    openConfirm();
                }
                setRow(current, "설치 확인 화면에서 [설치]를 눌러 주세요", -1);
                current.btn.setText("확인창");
                current.btn.setEnabled(true);
            } else if (st == PackageInstaller.STATUS_SUCCESS) {
                String pn = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME);
                if (pn != null) getSharedPreferences("pkg", MODE_PRIVATE).edit()
                        .putString(current.file.toLowerCase(Locale.ROOT), pn).apply();
                finish(current, true, "✅ 설치 완료");
            } else {
                String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                finish(current, false, "❌ 실패: " + (msg == null ? ("코드 " + st) : msg));
            }
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        int pad = dp(16);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("딘덴 앱모음");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        Button phoneSet = new Button(this);
        phoneSet.setText("폰 설정 한 번에 (무음·블루투스·위치·NFC 끄기·절전 켜기·밝기·세로 고정)");
        phoneSet.setOnClickListener(v -> phoneSetup());
        LinearLayout bRow = new LinearLayout(this);
        bRow.setOrientation(LinearLayout.HORIZONTAL);
        bRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView bl = new TextView(this);
        bl.setText("밝기 % (40 ≈ 200니트)  ");
        bl.setTextSize(16);
        bRow.addView(bl);
        brightIn = new EditText(this);
        brightIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        brightIn.setText(String.valueOf(getSharedPreferences("set", MODE_PRIVATE).getInt("bright3", 40)));
        brightIn.setEms(3);
        bRow.addView(brightIn);
        root.addView(bRow);
        root.addView(phoneSet);
        Button alertBtn = new Button(this);
        alertBtn.setText("재난문자 끄기");
        alertBtn.setOnClickListener(v -> disasterOff());
        root.addView(alertBtn);
        root.addView(loginBox());
        root.addView(storeBox());

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        Button refresh = new Button(this);
        refresh.setText("목록 새로고침");
        refresh.setOnClickListener(v -> load());
        top.addView(refresh, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        allBtn = new Button(this);
        allBtn.setText("모두 설치");
        allBtn.setOnClickListener(v -> installAll());
        top.addView(allBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(top);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        // 화면 전체(로그인·설정 칸부터 앱 목록까지)를 한 번에 스크롤
        root.setFocusableInTouchMode(true);   // 열자마자 입력칸으로 끌려가지 않게
        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);

        IntentFilter f = new IntentFilter(ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(resultReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(resultReceiver, f);

        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 설정(이 출처 허용)에서 돌아왔을 때 대기 중인 설치를 이어서 진행
        if (current == null && !queue.isEmpty()) ui.postDelayed(this::next, 300);
        refreshInstalled();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(resultReceiver); } catch (Exception ignored) { }
        super.onDestroy();
    }

    // ── 폰 설정 한 번에 ───────────────────────────
    // 모든 소리 0 + 무음, 블루투스 끄기, 밝기 최적화 끄기, 밝기 중간, 세로 화면 고정
    // 처음 한 번은 권한 3개(설정 변경, 방해 금지 접근, 근처 기기)를 켜야 함
    void phoneSetup() {
        if (!Settings.System.canWrite(this)) {
            Toast.makeText(this, "'시스템 설정 변경' 허용을 켠 뒤 돌아와서 다시 눌러 주세요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName())));
            return;
        }
        android.app.NotificationManager nm = (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (!nm.isNotificationPolicyAccessGranted()) {
            Toast.makeText(this, "'방해 금지 접근'에서 딘덴 앱모음을 허용한 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
            return;
        }
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "'근처 기기' 권한을 허용한 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show();
            requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"}, 7);
            return;
        }

        List<String> ok = new ArrayList<>(), bad = new ArrayList<>();

        // 1. 소리: 모든 볼륨 0, 무음 모드, 터치음·키패드음·잠금음 끄기
        try {
            android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            int[] streams = {android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.STREAM_RING,
                    android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.STREAM_SYSTEM,
                    android.media.AudioManager.STREAM_ALARM, android.media.AudioManager.STREAM_VOICE_CALL};
            for (int st : streams) {
                try { am.setStreamVolume(st, 0, 0); } catch (Exception ignored) { }
            }
            // 방해 금지 모드는 건드리지 않음: 무음으로 바꾼 뒤 방해 금지 상태가 바뀌었으면 원래대로 되돌림
            int zenBefore = nm.getCurrentInterruptionFilter();
            am.setRingerMode(android.media.AudioManager.RINGER_MODE_SILENT);
            if (nm.getCurrentInterruptionFilter() != zenBefore) {
                try { nm.setInterruptionFilter(zenBefore); } catch (Exception ignored) { }
            }
            ok.add("무음");
        } catch (Exception e) { bad.add("무음(" + e.getMessage() + ")"); }
        for (String k : new String[]{"sound_effects_enabled", "dtmf_tone", "lockscreen_sounds_enabled", "haptic_feedback_enabled"}) {
            try { Settings.System.putInt(getContentResolver(), k, 0); } catch (Exception ignored) { }
        }

        // 2. 블루투스 끄기
        try {
            android.bluetooth.BluetoothAdapter ba = android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (ba == null || !ba.isEnabled() || ba.disable()) ok.add("블루투스 끄기");
            else bad.add("블루투스 끄기");
        } catch (Exception e) { bad.add("블루투스 끄기(" + e.getMessage() + ")"); }

        // 2-1. 위치 끄기, NFC 끄기, 절전 켜기
        //   adb로 권한을 줘 둔 폰: 직접 바꿈 / 아니면: 빠른 설정 버튼을 접근성으로 대신 누름
        boolean viaTiles = false;
        if (checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                Settings.Secure.putInt(getContentResolver(), Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF);
                ok.add("위치 끄기");
            } catch (Exception e) { bad.add("위치 끄기(" + e.getMessage() + ")"); }
            // NFC 끄기 (같은 권한 필요, 숨은 기능이라 직접 호출)
            try {
                android.nfc.NfcAdapter na = android.nfc.NfcAdapter.getDefaultAdapter(this);
                if (na == null || !na.isEnabled()) ok.add("NFC 끄기");
                else {
                    Object r = na.getClass().getMethod("disable").invoke(na);
                    if (Boolean.TRUE.equals(r)) ok.add("NFC 끄기"); else bad.add("NFC 끄기");
                }
            } catch (Exception e) { bad.add("NFC 끄기(" + e.getClass().getSimpleName() + ")"); }
            // 절전 모드 켜기 (같은 권한 필요)
            try {
                boolean done = false;
                try {
                    android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                    Object r = pm.getClass().getMethod("setPowerSaveModeEnabled", boolean.class).invoke(pm, true);
                    done = Boolean.TRUE.equals(r);
                } catch (Exception ignored) { }
                if (!done) {
                    Settings.Global.putInt(getContentResolver(), "low_power", 1);
                    try { Settings.System.putInt(getContentResolver(), "psm_switch", 1); } catch (Exception ignored) { }
                }
                android.os.PowerManager pm2 = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (pm2.isPowerSaveMode()) ok.add("절전 켜기"); else bad.add("절전 켜기");
            } catch (Exception e) { bad.add("절전 켜기(" + e.getClass().getSimpleName() + ")"); }
        } else if (fillServiceOn() && GoogleFillService.setTiles(new String[][]{
                {"위치|Location", "off"}, {"NFC", "off"}, {"절전 모드|Power saving", "on"}},
                r -> ui.post(() -> status.setText(status.getText() + "\n빠른 설정:" + r)))) {
            viaTiles = true;
        } else {
            bad.add("위치·NFC·절전(접근성 '딘덴 구글 자동입력'을 켜 주세요)");
        }

        // 3. 밝기 최적화 끄기 + 밝기 중간 (밝기 막대 가운데에 해당하는 값)
        try {
            android.content.ContentResolver cr = getContentResolver();
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            int pct = 40;
            try { pct = Math.max(0, Math.min(100, Integer.parseInt(brightIn.getText().toString().trim()))); } catch (Exception ignored) { }
            getSharedPreferences("set", MODE_PRIVATE).edit().putInt("bright3", pct).apply();
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, sliderToValue(pct));
            ok.add("밝기 " + pct + "%");
        } catch (Exception e) { bad.add("밝기(" + e.getMessage() + ")"); }

        // 4. 세로 화면 고정 (자동 회전 끄기)
        try {
            Settings.System.putInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0);
            Settings.System.putInt(getContentResolver(), Settings.System.USER_ROTATION, android.view.Surface.ROTATION_0);
            ok.add("세로 고정");
        } catch (Exception e) { bad.add("세로 고정(" + e.getMessage() + ")"); }

        status.setText("폰 설정: " + (bad.isEmpty() ? "✅ 모두 완료" : "✅ " + TextUtils.join(", ", ok) + "  ❌ " + TextUtils.join(", ", bad)));
    }

    EditText brightIn;

    /** 밝기 막대 위치(%) → 실제 밝기 값(1~255). 안드로이드 밝기 막대는 곡선이라 50% ≈ 22 */
    static int sliderToValue(int pct) {
        // 삼성은 밝기 막대가 거의 직선이라 % 그대로 계산
        if ("samsung".equalsIgnoreCase(Build.MANUFACTURER)) return Math.max(1, Math.round(pct * 255 / 100f));
        double v = pct / 100.0, r;
        double R = 0.5, a = 0.17883277, b = 0.28466892, c = 0.55991073;
        r = v <= R ? (v / R) * (v / R) : Math.exp((v - c) / a) + b;
        double lin = Math.max(0, Math.min(1, r / 12.0));
        return (int) Math.round(1 + lin * 254);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 7 && res.length > 0 && res[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) phoneSetup();
    }

    // ── 재난문자 끄기 ───────────────────────────
    /** 폰에 있는 재난문자 설정 화면을 찾음 (기종마다 앱과 화면 이름이 달라서 직접 검색) */
    List<android.content.ComponentName> alertScreens() {
        List<android.content.ComponentName> out = new ArrayList<>();
        for (android.content.pm.PackageInfo pi : getPackageManager().getInstalledPackages(0)) {
            String pn = pi.packageName.toLowerCase(Locale.ROOT);
            if (!(pn.contains("cellbroadcast") || pn.contains("messaging") || pn.contains("mms") || pn.contains("cmas"))) continue;
            try {
                android.content.pm.ActivityInfo[] as = getPackageManager()
                        .getPackageInfo(pi.packageName, android.content.pm.PackageManager.GET_ACTIVITIES).activities;
                if (as == null) continue;
                for (android.content.pm.ActivityInfo a : as) {
                    String n = a.name.toLowerCase(Locale.ROOT);
                    if (!a.exported || !n.contains("setting")) continue;
                    if (n.contains("cellbroadcast") || n.contains("emergency") || n.contains("cmas") || n.contains("alert"))
                        out.add(new android.content.ComponentName(a.packageName, a.name));
                }
            } catch (Exception ignored) { }
        }
        return out;
    }

    void disasterOff() {
        if (!fillServiceOn()) {
            Toast.makeText(this, "접근성 > 설치된 앱 > '딘덴 구글 자동입력'을 켠 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        for (android.content.ComponentName cn : alertScreens()) {
            try {
                startActivity(new Intent(Intent.ACTION_MAIN).setComponent(cn).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) { continue; }
            boolean on = GoogleFillService.alertsOff(cn.getPackageName(), r -> ui.post(() -> {
                status.setText(r);
                Toast.makeText(getApplicationContext(), r, Toast.LENGTH_LONG).show();
            }));
            if (!on) Toast.makeText(this, "접근성 '딘덴 구글 자동입력'을 껐다가 다시 켜 주세요", Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, "이 기종은 자동으로 못 엽니다. 설정 검색창에 '재난'을 쳐서 꺼 주세요", Toast.LENGTH_LONG).show();
        startActivity(new Intent(Settings.ACTION_SETTINGS));
    }

    // ── 구글 로그인 ─────────────────────────────
    EditText idIn, pwIn;

    LinearLayout loginBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(10), 0, dp(6));

        TextView h = new TextView(this);
        h.setText("구글 로그인");
        h.setTextSize(17);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(h);

        idIn = new EditText(this);
        idIn.setHint("구글 아이디 (이메일)");
        idIn.setSingleLine(true);
        idIn.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        box.addView(idIn);

        pwIn = new EditText(this);
        pwIn.setHint("비밀번호");
        pwIn.setSingleLine(true);
        pwIn.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(pwIn);

        Button go = new Button(this);
        go.setText("구글 로그인 (이 폰에 계정 저장)");
        go.setOnClickListener(v -> googleLogin());
        box.addView(go);

        savedBox = new LinearLayout(this);
        savedBox.setOrientation(LinearLayout.VERTICAL);
        box.addView(savedBox);
        showSaved();
        return box;
    }

    // ── 이 폰에만 저장하는 계정 목록 (깃허브·앱 파일에는 안 들어감) ──
    LinearLayout savedBox;
    // 앱에 기본으로 들어가는 계정 {아이디, 비밀번호} — 저장소가 공개라 누구나 볼 수 있음
    static final String[][] PRESETS = {
            {"b83544195@gmail.com", "dinden07!"},
            {"fkwowjk97@gmail.com", "dinden00!"},
            {"kfosksnoo732@gmail.com", "dinden00!"},
    };

    JSONObject savedAccounts() {
        try { return new JSONObject(getSharedPreferences("acc", MODE_PRIVATE).getString("list", "{}")); }
        catch (Exception e) { return new JSONObject(); }
    }

    void saveAccounts(JSONObject o) {
        getSharedPreferences("acc", MODE_PRIVATE).edit().putString("list", o.toString()).apply();
        showSaved();
    }

    void showSaved() {
        savedBox.removeAllViews();
        JSONObject o = savedAccounts();
        for (String[] pr : PRESETS) {
            if (o.has(pr[0])) continue;
            Button b = new Button(this);
            b.setText(pr[0]);
            b.setAllCaps(false);
            b.setOnClickListener(v -> startLogin(pr[0], pr[1]));
            savedBox.addView(b);
        }
        if (o.length() == 0) return;
        TextView t = new TextView(this);
        t.setText("저장된 계정 · 누르면 바로 로그인 · 길게 누르면 삭제");
        t.setTextSize(13);
        savedBox.addView(t);
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String id = it.next();
            String pw = o.optString(id);
            Button b = new Button(this);
            b.setText(id);
            b.setAllCaps(false);
            b.setOnClickListener(v -> startLogin(id, pw));
            b.setOnLongClickListener(v -> {
                JSONObject cur = savedAccounts();
                cur.remove(id);
                saveAccounts(cur);
                Toast.makeText(this, id + " 삭제했습니다", Toast.LENGTH_SHORT).show();
                return true;
            });
            savedBox.addView(b);
        }
    }

    // ── 플레이스토어 설치 (틱톡라이트, 틱톡) ─────────────
    static final String TT_LITE = "com.ss.android.ugc.tiktok.lite";
    static final String TT = "com.ss.android.ugc.trill";
    static final String FILL = "com.arumcomm.fillstorage";

    LinearLayout storeBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(6), 0, dp(6));
        TextView h = new TextView(this);
        h.setText("플레이스토어 설치");
        h.setTextSize(17);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(h);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button lite = new Button(this);
        lite.setText("틱톡라이트");
        lite.setOnClickListener(v -> storeInstall(TT_LITE));
        Button tt = new Button(this);
        tt.setText("틱톡");
        tt.setOnClickListener(v -> storeInstall(TT));
        Button both = new Button(this);
        both.setText("둘 다 설치");
        both.setOnClickListener(v -> storeInstall(TT_LITE, TT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(lite, lp);
        row.addView(tt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(both, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        Button openLite = new Button(this);
        openLite.setText("틱톡라이트 스토어");
        openLite.setOnClickListener(v -> openApp(TT_LITE));
        Button openTt = new Button(this);
        openTt.setText("틱톡 스토어");
        openTt.setOnClickListener(v -> openApp(TT));
        row2.addView(openLite, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row2.addView(openTt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        box.addView(row2);

        Button fill = new Button(this);
        fill.setText("저장공간 채우기");
        fill.setOnClickListener(v -> storeInstall(FILL));
        box.addView(fill);
        return box;
    }

    /** 플레이스토어의 그 앱 화면만 열기 ([설치]는 안 누름) */
    void openApp(String pkg) {
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + pkg));
        i.setPackage("com.android.vending");
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=" + pkg)));
        }
    }

    void storeInstall(String... pkgs) {
        if (!fillServiceOn()) {
            Toast.makeText(this, "접근성 > 설치된 앱 > '딘덴 구글 자동입력'을 켠 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        GoogleFillService.storeInstall(pkgs);
        Toast.makeText(this, "플레이스토어를 열고 [설치]를 누릅니다", Toast.LENGTH_SHORT).show();
    }

    boolean fillServiceOn() {
        String on = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return on != null && on.contains(getPackageName() + "/");
    }

    void googleLogin() {
        String id = idIn.getText().toString().trim();
        String pw = pwIn.getText().toString();
        if (TextUtils.isEmpty(id) || TextUtils.isEmpty(pw)) {
            Toast.makeText(this, "아이디와 비밀번호를 적어 주세요", Toast.LENGTH_SHORT).show();
            return;
        }
        try { JSONObject o = savedAccounts(); o.put(id, pw); saveAccounts(o); } catch (Exception ignored) { }
        idIn.setText("");
        pwIn.setText("");
        startLogin(id, pw);
    }

    void startLogin(String id, String pw) {
        if (!fillServiceOn()) {
            Toast.makeText(this, "접근성 > 설치된 앱 > '딘덴 구글 자동입력'을 켠 뒤 다시 눌러 주세요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        GoogleFillService.start(id, pw);
        try {
            Intent i = new Intent(Settings.ACTION_ADD_ACCOUNT);
            i.putExtra(Settings.EXTRA_ACCOUNT_TYPES, new String[]{"com.google"});
            startActivity(i);
        } catch (Exception e) {
            GoogleFillService.clear();
            Toast.makeText(this, "구글 로그인 화면을 열지 못했습니다: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    void setStatus(String s) {
        ui.post(() -> status.setText(s));
    }

    /** 줄 상태 글자와 진행 막대 바꾸기. pct: 0~100, -1 이면 막대를 움직이는 모양(모름) */
    void setRow(Item it, String text, int pct) {
        ui.post(() -> {
            if (it.state == null) return;
            it.state.setText(text);
            it.state.setVisibility(TextView.VISIBLE);
            it.bar.setVisibility(ProgressBar.VISIBLE);
            if (pct < 0) it.bar.setIndeterminate(true);
            else { it.bar.setIndeterminate(false); it.bar.setProgress(pct); }
        });
    }

    static boolean hidden(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        for (String h : HIDE) if (low.contains(h.toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    void load() {
        if (current != null) {
            status.setText("설치가 끝난 뒤 새로고침해 주세요");
            return;
        }
        setStatus("목록 불러오는 중...");
        pool.execute(() -> {
            try {
                List<Item> found = new ArrayList<>();
                List<String> seen = new ArrayList<>();
                int ok = 0;
                for (String repo : REPOS) {
                    JSONArray rel;
                    try {
                        rel = new JSONArray(httpGet("https://api.github.com/repos/" + repo + "/releases?per_page=50"));
                        ok++;
                    } catch (Exception e) {
                        continue;
                    }
                    for (int i = 0; i < rel.length(); i++) {
                        JSONArray assets = rel.getJSONObject(i).optJSONArray("assets");
                        if (assets == null) continue;
                        for (int j = 0; j < assets.length(); j++) {
                            JSONObject a = assets.getJSONObject(j);
                            String name = a.optString("name");
                            String low = name.toLowerCase(Locale.ROOT);
                            if (!(low.endsWith(".apk") || low.endsWith(".apks") || low.endsWith(".zip") || low.endsWith(".xapk")))
                                continue;
                            if (hidden(name) || seen.contains(low)) continue;
                            seen.add(low);
                            Item it = new Item();
                            it.file = name;
                            it.title = niceName(name.replaceAll("(?i)\\.(apk|apks|zip|xapk)$", ""));
                            it.url = a.optString("browser_download_url");
                            it.size = a.optLong("size");
                            found.add(it);
                        }
                    }
                }
                if (ok == 0) throw new Exception("저장소에 연결하지 못했습니다");
                ui.post(() -> show(found));
            } catch (Exception e) {
                setStatus("목록을 불러오지 못했습니다: " + e.getMessage());
            }
        });
    }

    void show(List<Item> found) {
        items.clear();
        items.addAll(found);
        list.removeAllViews();
        status.setText(items.isEmpty() ? "올라온 앱이 없습니다" : "앱 " + items.size() + "개 · [설치] 또는 [모두 설치]를 누르세요");
        for (Item it : items) {
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(0, dp(10), 0, dp(10));

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);

            TextView t = new TextView(this);
            t.setText(it.title + "\n" + String.format(Locale.ROOT, "%.1f MB", it.size / 1048576.0)
                    + (it.file.toLowerCase(Locale.ROOT).endsWith(".apk") ? "" : " · 분할 앱"));
            t.setTextSize(17);
            t.setTextColor(Color.BLACK);
            row.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            it.btn = new Button(this);
            it.btn.setText("설치");
            it.btn.setOnClickListener(v -> onRowButton(it));
            row.addView(it.btn);
            box.addView(row);

            it.bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            it.bar.setMax(100);
            it.bar.setVisibility(ProgressBar.GONE);
            box.addView(it.bar);

            it.state = new TextView(this);
            it.state.setTextSize(14);
            it.state.setVisibility(TextView.GONE);
            box.addView(it.state);

            list.addView(box);
        }
        refreshInstalled();
    }

    void onRowButton(Item it) {
        if (it == current && pendingConfirm != null) { openConfirm(); return; }   // 확인창 다시 열기
        if (it == current || queue.contains(it)) return;
        queue.add(it);
        setRow(it, "대기 중", 0);
        it.btn.setEnabled(false);
        next();
    }

    void installAll() {
        int n = 0;
        for (Item it : items) {
            if (it == current || queue.contains(it) || installed(it)) continue;
            queue.add(it);
            setRow(it, "대기 중", 0);
            it.btn.setEnabled(false);
            n++;
        }
        if (n == 0) { status.setText("모두 설치되어 있습니다"); return; }
        status.setText("모두 설치: " + n + "개를 차례대로 설치합니다");
        next();
    }

    void openConfirm() {
        if (pendingConfirm == null) return;
        try { startActivity(pendingConfirm); } catch (Exception e) { status.setText("설치 확인 화면을 열지 못했습니다: " + e.getMessage()); }
    }

    /** 대기열에서 다음 앱을 꺼내 설치 */
    void next() {
        if (current != null || queue.isEmpty()) {
            if (current == null && queue.isEmpty()) allBtn.setEnabled(true);
            return;
        }
        if (!getPackageManager().canRequestPackageInstalls()) {
            status.setText("먼저 '이 출처 허용'을 켠 뒤 돌아오면 자동으로 이어서 설치합니다");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        allBtn.setEnabled(false);
        Item it = queue.poll();
        current = it;
        pendingConfirm = null;
        int left = queue.size();
        status.setText("설치 중: " + it.title + (left > 0 ? "  (남은 앱 " + left + "개)" : ""));
        setRow(it, "받는 중 0%", 0);
        pool.execute(() -> download(it));
    }

    void finish(Item it, boolean ok, String msg) {
        ui.removeCallbacks(timeout);
        setRow(it, msg, ok ? 100 : 0);
        ui.post(() -> {
            it.btn.setText(ok ? "다시 설치" : "다시 시도");
            it.btn.setEnabled(true);
            if (current == it) { current = null; currentSession = -1; pendingConfirm = null; }
            if (queue.isEmpty()) {
                status.setText(ok ? "끝났습니다 · " + it.title + " 설치 완료" : "끝났습니다 · " + it.title + " 실패 (다시 시도를 눌러 주세요)");
            }
            next();
        });
    }

    void download(Item it) {
        PackageInstaller pi = getPackageManager().getPackageInstaller();
        int sid = -1;
        try {
            PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            sid = pi.createSession(p);
            currentSession = sid;
            PackageInstaller.Session s = pi.openSession(sid);
            HttpURLConnection c = open(it.url);
            long total = it.size > 0 ? it.size : c.getContentLengthLong();
            InputStream raw = new BufferedInputStream(c.getInputStream(), 1 << 16);
            CountingStream in = new CountingStream(raw, it, total);
            if (it.file.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                OutputStream o = s.openWrite("base.apk", 0, total > 0 ? total : -1);
                pump(in, o);
                s.fsync(o);
                o.close();
            } else {
                ZipInputStream z = new ZipInputStream(in);
                ZipEntry e;
                int n = 0;
                while ((e = z.getNextEntry()) != null) {
                    String en = e.getName();
                    if (e.isDirectory() || !en.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
                    OutputStream o = s.openWrite("p" + n + "_" + new File(en).getName(), 0, -1);
                    pump(z, o);
                    s.fsync(o);
                    o.close();
                    n++;
                }
                if (n == 0) throw new Exception("묶음 안에 APK가 없습니다");
            }
            raw.close();
            c.disconnect();

            setRow(it, "설치 중...", -1);
            Intent i = new Intent(ACTION).setPackage(getPackageName());
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent cb = PendingIntent.getBroadcast(this, sid, i, fl);
            s.commit(cb.getIntentSender());
            s.close();
            ui.postDelayed(timeout, RESULT_TIMEOUT_MS);
        } catch (Exception ex) {
            if (sid != -1) try { pi.abandonSession(sid); } catch (Exception ignored) { }
            String m = ex.getMessage();
            finish(it, false, "❌ 실패: " + (m == null ? ex.getClass().getSimpleName() : m));
        }
    }

    /** 받은 양을 세서 퍼센트로 보여 주는 입력 통로 */
    class CountingStream extends InputStream {
        final InputStream in;
        final Item it;
        final long total;
        long done = 0;
        int lastPct = -1;

        CountingStream(InputStream in, Item it, long total) { this.in = in; this.it = it; this.total = total; }

        void tick(long n) {
            if (n <= 0) return;
            done += n;
            int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : -1;
            if (pct != lastPct) {
                lastPct = pct;
                String mb = String.format(Locale.ROOT, "%.1f", done / 1048576.0)
                        + (total > 0 ? String.format(Locale.ROOT, " / %.1f MB", total / 1048576.0) : " MB");
                setRow(it, "받는 중 " + (pct >= 0 ? pct + "%  " : "") + mb, pct);
            }
        }

        @Override public int read() throws java.io.IOException { int r = in.read(); if (r >= 0) tick(1); return r; }
        @Override public int read(byte[] b, int off, int len) throws java.io.IOException { int r = in.read(b, off, len); tick(r); return r; }
        @Override public void close() throws java.io.IOException { in.close(); }
    }

    static void pump(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
    }

    static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "DindenStore");
        int code = c.getResponseCode();
        if (code != 200) throw new Exception("서버 응답 " + code);
        return c;
    }

    static String httpGet(String url) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) bo.write(buf, 0, r);
            return bo.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }
}
