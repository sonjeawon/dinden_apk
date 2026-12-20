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
import android.widget.Button;
import android.widget.LinearLayout;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 딘덴 앱모음: 공개 저장소 sonjeawon/dinden_apk 의 릴리스에 올린 APK(.apk) 와
 * 분할 앱 묶음(.zip / .apks / .xapk) 을 목록으로 보여 주고, 누르면 받아서 바로 설치한다.
 */
public class MainActivity extends Activity {

    // 이 저장소들의 릴리스에 올린 파일을 모두 모아서 보여 줌 (한 곳이 없거나 실패해도 나머지는 보임)
    static final String[] REPOS = {"sonjeawon/dinden_apk", "yutyubpeumi13-cmyk/dinden_apk"};
    static final String ACTION = "com.dinden.store.INSTALL_RESULT";
    // 목록에서 뺄 파일 (이름에 이 글자가 들어 있으면 안 보임)
    static final String[] HIDE = {"dinden_store", "snapnews", "snap_news", "스냅뉴스", "스냅", "dinden_tiktok_slow", "slow"};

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

    static String niceName(String base) {
        String low = base.toLowerCase(Locale.ROOT);
        for (String[] n : NAMES) if (low.startsWith(n[0])) return n[1];
        return base;
    }

    static class Item {
        String file, title, url;
        long size;
    }

    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService pool = Executors.newSingleThreadExecutor();
    LinearLayout list;
    TextView status;
    volatile boolean busy = false;

    final BroadcastReceiver resultReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            int st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
            String name = intent.getStringExtra("name");
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(confirm);
                }
                setStatus("설치 화면에서 [설치]를 눌러 주세요: " + name);
            } else if (st == PackageInstaller.STATUS_SUCCESS) {
                busy = false;
                setStatus("✅ 설치 완료: " + name);
            } else {
                busy = false;
                String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                setStatus("❌ 설치 실패: " + name + " (" + (msg == null ? st : msg) + ")");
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

        status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status);

        Button refresh = new Button(this);
        refresh.setText("목록 새로고침");
        refresh.setOnClickListener(v -> load());
        root.addView(refresh);

        ScrollView sv = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        sv.addView(list);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        IntentFilter f = new IntentFilter(ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(resultReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(resultReceiver, f);

        load();
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(resultReceiver); } catch (Exception ignored) { }
        super.onDestroy();
    }

    int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    void setStatus(String s) {
        ui.post(() -> status.setText(s));
    }

    static boolean hidden(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        for (String h : HIDE) if (low.contains(h.toLowerCase(Locale.ROOT))) return true;
        return false;
    }

    void load() {
        setStatus("목록 불러오는 중...");
        pool.execute(() -> {
            try {
                List<Item> items = new ArrayList<>();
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
                        if (hidden(name) || seen.contains(name.toLowerCase(Locale.ROOT))) continue;
                        seen.add(name.toLowerCase(Locale.ROOT));
                        Item it = new Item();
                        it.file = name;
                        it.title = niceName(name.replaceAll("(?i)\\.(apk|apks|zip|xapk)$", ""));
                        it.url = a.optString("browser_download_url");
                        it.size = a.optLong("size");
                        items.add(it);
                    }
                }
                }
                if (ok == 0) throw new Exception("저장소에 연결하지 못했습니다");
                ui.post(() -> show(items));
            } catch (Exception e) {
                setStatus("목록을 불러오지 못했습니다: " + e.getMessage());
            }
        });
    }

    void show(List<Item> items) {
        list.removeAllViews();
        status.setText(items.isEmpty() ? "올라온 앱이 없습니다" : "앱 " + items.size() + "개 · [설치]를 누르세요");
        for (Item it : items) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(10), 0, dp(10));

            TextView t = new TextView(this);
            t.setText(it.title + "\n" + String.format(Locale.ROOT, "%.1f MB", it.size / 1048576.0)
                    + (it.file.toLowerCase(Locale.ROOT).endsWith(".apk") ? "" : " · 분할 앱"));
            t.setTextSize(17);
            t.setTextColor(Color.BLACK);
            row.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            Button btn = new Button(this);
            btn.setText("설치");
            btn.setOnClickListener(v -> install(it));
            row.addView(btn);

            list.addView(row);
        }
    }

    void install(Item it) {
        if (busy) {
            status.setText("다른 앱을 설치하는 중입니다. 끝난 뒤 다시 눌러 주세요");
            return;
        }
        if (!getPackageManager().canRequestPackageInstalls()) {
            status.setText("먼저 '이 출처 허용'을 켠 뒤 돌아와서 다시 [설치]를 누르세요");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        busy = true;
        setStatus("받는 중: " + it.title);
        pool.execute(() -> {
            PackageInstaller pi = getPackageManager().getPackageInstaller();
            int sid = -1;
            try {
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                sid = pi.createSession(p);
                PackageInstaller.Session s = pi.openSession(sid);
                HttpURLConnection c = open(it.url);
                InputStream in = new BufferedInputStream(c.getInputStream(), 1 << 16);
                long[] done = {0};
                if (it.file.toLowerCase(Locale.ROOT).endsWith(".apk")) {
                    OutputStream o = s.openWrite("base.apk", 0, it.size > 0 ? it.size : -1);
                    pump(in, o, it, done);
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
                        pump(z, o, it, done);
                        s.fsync(o);
                        o.close();
                        n++;
                    }
                    if (n == 0) throw new Exception("묶음 안에 APK가 없습니다");
                }
                in.close();
                c.disconnect();

                Intent i = new Intent(ACTION).setPackage(getPackageName()).putExtra("name", it.title);
                int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent cb = PendingIntent.getBroadcast(this, sid, i, fl);
                setStatus("설치 준비 중: " + it.title);
                s.commit(cb.getIntentSender());
                s.close();
            } catch (Exception ex) {
                if (sid != -1) try { pi.abandonSession(sid); } catch (Exception ignored) { }
                busy = false;
                setStatus("❌ 실패: " + it.title + " (" + ex.getMessage() + ")");
            }
        });
    }

    void pump(InputStream in, OutputStream out, Item it, long[] done) throws Exception {
        byte[] buf = new byte[1 << 16];
        long last = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
            done[0] += r;
            if (done[0] - last >= (1 << 20)) {
                last = done[0];
                String tot = it.size > 0 ? String.format(Locale.ROOT, " / %.1f", it.size / 1048576.0) : "";
                setStatus(String.format(Locale.ROOT, "받는 중: %s  %.1f%s MB", it.title, done[0] / 1048576.0, tot));
            }
        }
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
