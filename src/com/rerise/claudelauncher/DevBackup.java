package com.rerise.claudelauncher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;

/**
 * スマホの中にしか無いものを置き場（右腕メモと同じサーバー）に控えて、新しいスマホで戻す（2026-12-05）。
 *
 * きっかけ：スマホ（Galaxy S24）が壊れて同じ機種に交換したとき、ホームのアイコン一覧・タブの並び・テーマなどが消えた。
 * 本人の指示「切れてないものがあると困るので、絶対に引き継げるように」。右腕ボードの DevBackup.kt（6.28）と同じ決まり。
 *
 * 置き場の board 表、kind = devbak、id "claude-launcher"（いちばん新しい）と "claude-launcher@YYYY-MM-DD"（日ごとの控え）。
 * 中身：{v:1, at, app, prefs:{ファイル名:{キー:[型,値]}}}。型は s(文字) b(真偽) i l f S(文字の集合)。
 *
 * 控えるもの
 *  - claude_launcher：丸ごと（ホームのアイコン一覧・お知らせの設定）。更新の状態だけ外す
 *  - claude_talks：タブの並び・今のタブ・並べ方・外したトーク・テーマ
 *  - claude_talks の "talks_local"：トークのうち手元にしか無いもの（ピン留め・自分で並べた順・色・開き先・手で足したトーク）。
 *    最後の一言・時刻・丸などは置き場（kind=talk）が正本なので入れない（入れると同期のたびに中身が変わって控えが増えるため）
 * 控えないもの
 *  - 置き場の住所と合言葉（控えを取りに行く鍵そのもの）、プッシュ通知の設定（新しいスマホで取り直す）
 *
 * 戻す：置き場につないだ最初の1回だけ、しかも入れて14日以内のスマホだけ（それ以外は戻さずに控え始める）。
 *       メニューの「控えから戻す」は常に戻す。戻し終わる（ready）までは控えを送らない
 *       （新しいスマホの空っぽの設定で、古いスマホの控えを上書きしないため）。
 */
public class DevBackup {

    private static final String P = "devbak";
    private static final String KIND = "devbak";
    private static final String ID = "claude-launcher";
    private static final String F_LAUNCHER = "claude_launcher";
    private static final String F_TALKS = "claude_talks";

    /** claude_launcher のうち控えないもの（更新の状態） */
    private static final Set<String> LAUNCHER_DENY = new HashSet<String>();
    /** claude_talks のうち控えるもの */
    private static final Set<String> TALKS_ALLOW = new HashSet<String>();

    static {
        LAUNCHER_DENY.add("last_update_check");
        LAUNCHER_DENY.add("auto_update_state");
        LAUNCHER_DENY.add("auto_update_last");
        TALKS_ALLOW.add("tabs");
        TALKS_ALLOW.add("current_tab");
        TALKS_ALLOW.add("manual_order");
        TALKS_ALLOW.add("dismissed");
        TALKS_ALLOW.add("theme_mode");
    }

    private static volatile boolean busy = false;
    private static volatile boolean pending = false;

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------ 入口

    /** 設定を変えた直後に呼ぶ。少し待ってから控える（続けて呼ばれても1回にまとめる） */
    public static void soon(Context context) {
        if (pending) return;
        pending = true;
        final Context app = context.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(4000);
                } catch (InterruptedException ignored) {
                }
                pending = false;
                tick(app);
            }
        }).start();
    }

    /**
     * アプリを開くたびに呼ぶ（裏のスレッドで）。まだ戻していなければ戻す。戻し終わっていれば、変わったぶんを控える。
     * @return いま控えから戻したとき true（呼んだ側で画面を読み直す）
     */
    public static boolean tick(Context context) {
        Context c = context.getApplicationContext();
        if (!TalkStore.hasServer(c) || busy) return false;
        busy = true;
        try {
            if (!sp(c).getBoolean("ready", false)) {
                restore(c, false);
                return sp(c).getLong("restoredAt", 0) > System.currentTimeMillis() - 60000;
            }
            push(c, false);
            return false;
        } catch (Throwable e) {
            sp(c).edit().putString("err", e.toString()).apply();
            return false;
        } finally {
            busy = false;
        }
    }

    // ------------------------------------------------------------------ 控える

    /** いまのスマホの中身を1つにまとめる（キーは名前順。順番が揺れて控えが無駄に増えないように） */
    private static JSONObject snapshot(Context c) throws Exception {
        JSONObject prefs = new JSONObject();

        JSONObject l = new JSONObject();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(
                c.getSharedPreferences(F_LAUNCHER, Context.MODE_PRIVATE).getAll()).entrySet()) {
            if (LAUNCHER_DENY.contains(e.getKey())) continue;
            JSONArray v = typed(e.getValue());
            if (v != null) l.put(e.getKey(), v);
        }
        prefs.put(F_LAUNCHER, l);

        JSONObject t = new JSONObject();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(
                c.getSharedPreferences(F_TALKS, Context.MODE_PRIVATE).getAll()).entrySet()) {
            if (!TALKS_ALLOW.contains(e.getKey())) continue;
            JSONArray v = typed(e.getValue());
            if (v != null) t.put(e.getKey(), v);
        }
        t.put("talks_local", new JSONArray().put("s").put(talksLocal(c).toString()));
        prefs.put(F_TALKS, t);

        return new JSONObject()
                .put("v", 1)
                .put("prefs", prefs)
                .put("app", Updater.currentName(c));
    }

    private static JSONArray typed(Object v) throws Exception {
        JSONArray a = new JSONArray();
        if (v instanceof String) return a.put("s").put(v);
        if (v instanceof Boolean) return a.put("b").put(v);
        if (v instanceof Integer) return a.put("i").put(v);
        if (v instanceof Long) return a.put("l").put(v);
        if (v instanceof Float) return a.put("f").put(((Float) v).doubleValue());
        if (v instanceof Set) {
            JSONArray s = new JSONArray();
            for (Object o : new java.util.TreeSet<Object>((Set<?>) v)) s.put(String.valueOf(o));
            return a.put("S").put(s);
        }
        return null;
    }

    /** トークのうち手元にしか無いものだけを抜き出す */
    private static JSONArray talksLocal(Context c) throws Exception {
        JSONArray out = new JSONArray();
        for (Talk t : TalkStore.load(c)) {
            JSONObject o = new JSONObject()
                    .put("sid", t.sid == null ? "" : t.sid)
                    .put("name", t.name)
                    .put("url", t.url)
                    .put("tab", t.tab)
                    .put("pinned", t.pinned)
                    .put("order", t.order)
                    .put("color", t.color)
                    .put("pkg", t.pkg == null ? "" : t.pkg);
            out.put(o);
        }
        return out;
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes("UTF-8"));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 16; i++) b.append(String.format("%02x", d[i]));
            return b.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }

    /**
     * 置き場へ送る。中身が前回と同じで、前回から20時間たっていなければ送らない。
     * @param force 中身が同じでも送る（メニューから押したとき）
     * @return 画面に出す一言
     */
    public static String push(Context c, boolean force) {
        if (!TalkStore.hasServer(c)) return "置き場につながっていません（メニュー →「サーバー連携」）";
        if (!sp(c).getBoolean("ready", false)) return "まだ控えから戻していません。先に戻します";
        try {
            JSONObject snap = snapshot(c);
            String body = snap.toString();
            String h = hash(body);
            long now = System.currentTimeMillis();
            if (!force && h.equals(sp(c).getString("hash", ""))
                    && now - sp(c).getLong("pushedAt", 0) < 20L * 3600 * 1000) {
                return "変わったところはありません";
            }
            String day = day(now, "yyyy-MM-dd");
            JSONObject main = new JSONObject(body).put("id", ID).put("at", now);
            JSONObject daily = new JSONObject(body).put("id", ID + "@" + day).put("at", now);
            JSONObject req = new JSONObject().put("kind", KIND).put("items", new JSONArray().put(main).put(daily));
            String r = http(c, "POST", "/v1/board", req.toString());
            if (r == null) return "控えを送れませんでした（通信）";
            sp(c).edit().putString("hash", h).putLong("pushedAt", now).putInt("count", count(snap)).apply();
            return "控えました";
        } catch (Exception e) {
            return "控えを送れませんでした（" + e.getClass().getSimpleName() + "）";
        }
    }

    private static int count(JSONObject snap) {
        int n = 0;
        JSONObject pr = snap.optJSONObject("prefs");
        if (pr == null) return 0;
        java.util.Iterator<String> it = pr.keys();
        while (it.hasNext()) {
            JSONObject o = pr.optJSONObject(it.next());
            if (o != null) n += o.length();
        }
        return n;
    }

    // ------------------------------------------------------------------ 戻す

    /**
     * 置き場の控えを読んで、このスマホに書き戻す。
     * @param manual メニューの「控えから戻す」から（すでに戻してあっても、もう一度戻す）
     */
    public static String restore(Context c, boolean manual) {
        if (!TalkStore.hasServer(c)) return "置き場につながっていません（メニュー →「サーバー連携」）";
        String text = http(c, "GET", "/v1/board?kind=" + KIND + "&id=" + ID, null);
        if (text == null) return "控えを読めませんでした（通信）"; // ready にしない＝次に開いたときにやり直す
        try {
            JSONArray items = new JSONObject(text).optJSONArray("items");
            JSONObject best = null;
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o = items.optJSONObject(i);
                    if (o != null && ID.equals(o.optString("id"))) {
                        best = o;
                        break;
                    }
                }
            }
            if (best == null) {
                sp(c).edit().putBoolean("ready", true).putString("restored", "控えはまだありませんでした").apply();
                return "置き場に控えはまだありません（このスマホから控え始めます）";
            }
            // 自動で戻すのは、入れて14日以内のスマホだけ（右腕ボード 6.31 と同じ安全策）。
            // 前から使っているスマホが後から 3.2 に上がったとき、新しいスマホが先に送った空に近い控えで潰さないため。
            // メニューの「控えから戻す」（manual）は常に戻す
            if (!manual && !freshInstall(c)) {
                sp(c).edit().putBoolean("ready", true)
                        .putString("restored", "このスマホの設定をそのまま使い、ここから控え始めました").apply();
                return "このスマホの設定を控え始めました";
            }
            apply(c, best);
            long at = best.optLong("at", 0);
            String when = at > 0 ? day(at, "M/d HH:mm") : "?";
            sp(c).edit().putBoolean("ready", true)
                    .putString("restored", when + " の控え（v" + best.optString("app", "?") + "）から戻しました")
                    .putLong("restoredAt", System.currentTimeMillis())
                    .apply();
            return when + " の控えから戻しました";
        } catch (Exception e) {
            return "控えを戻せませんでした（" + e.getClass().getSimpleName() + "）";
        }
    }

    /** 入れてから14日以内か（PackageInfo.firstInstallTime。上書き更新では変わらない） */
    private static boolean freshInstall(Context c) {
        try {
            long t = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).firstInstallTime;
            return System.currentTimeMillis() - t < 14L * 24 * 3600 * 1000;
        } catch (Throwable e) {
            return false;
        }
    }

    private static void apply(Context c, JSONObject snap) throws Exception {
        JSONObject prefs = snap.optJSONObject("prefs");
        if (prefs == null) return;

        JSONObject l = prefs.optJSONObject(F_LAUNCHER);
        if (l != null) {
            SharedPreferences.Editor ed = c.getSharedPreferences(F_LAUNCHER, Context.MODE_PRIVATE).edit();
            java.util.Iterator<String> it = l.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!LAUNCHER_DENY.contains(k)) put(ed, k, l.optJSONArray(k));
            }
            ed.commit();
        }

        JSONObject t = prefs.optJSONObject(F_TALKS);
        if (t != null) {
            SharedPreferences.Editor ed = c.getSharedPreferences(F_TALKS, Context.MODE_PRIVATE).edit();
            java.util.Iterator<String> it = t.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (TALKS_ALLOW.contains(k) && !"tabs".equals(k)) put(ed, k, t.optJSONArray(k));
            }
            ed.commit();
            // タブ：控えの並びを先に、このスマホで増えていたタブは後ろに足す
            JSONArray tabsA = t.optJSONArray("tabs");
            if (tabsA != null) {
                List<String> saved = new ArrayList<String>();
                try {
                    JSONArray arr = new JSONArray(tabsA.optString(1, "[]"));
                    for (int i = 0; i < arr.length(); i++) saved.add(arr.optString(i));
                } catch (Exception ignored) {
                }
                for (String now : TalkStore.loadTabs(c)) if (!saved.contains(now)) saved.add(now);
                if (!saved.isEmpty()) TalkStore.saveTabsQuiet(c, saved);
            }
            JSONArray tl = t.optJSONArray("talks_local");
            if (tl != null) mergeTalks(c, new JSONArray(tl.optString(1, "[]")));
        }
    }

    private static void put(SharedPreferences.Editor ed, String k, JSONArray a) {
        if (a == null) return;
        String type = a.optString(0);
        if ("s".equals(type)) ed.putString(k, a.optString(1));
        else if ("b".equals(type)) ed.putBoolean(k, a.optBoolean(1));
        else if ("i".equals(type)) ed.putInt(k, a.optInt(1));
        else if ("l".equals(type)) ed.putLong(k, a.optLong(1));
        else if ("f".equals(type)) ed.putFloat(k, (float) a.optDouble(1));
        else if ("S".equals(type)) {
            JSONArray arr = a.optJSONArray(1);
            Set<String> s = new HashSet<String>();
            if (arr != null) for (int i = 0; i < arr.length(); i++) s.add(arr.optString(i));
            ed.putStringSet(k, s);
        }
    }

    /**
     * トークの控えを手元に混ぜる。
     * 置き場にあるトーク：手元の同じトークにピン留め・並び・色・開き先を写す。手元にまだ無ければ足す（中身は次の同期で入る）。
     * 置き場から消えていたトークは戻さない。手で足したトーク（置き場に無いもの）は、同じURLが無ければ足す。
     */
    private static void mergeTalks(Context c, JSONArray saved) {
        Set<String> onServer = null;
        JSONArray srv = TalkSync.fetch(c);
        if (srv != null) {
            onServer = new HashSet<String>();
            for (int i = 0; i < srv.length(); i++) {
                JSONObject o = srv.optJSONObject(i);
                if (o != null) onServer.add(o.optString("id"));
            }
        }
        List<Talk> talks = TalkStore.load(c);
        List<String> tabs = TalkStore.loadTabs(c);
        for (int i = 0; i < saved.length(); i++) {
            JSONObject b = saved.optJSONObject(i);
            if (b == null) continue;
            String sid = b.optString("sid", "");
            String url = b.optString("url", "");
            Talk hit = null;
            for (Talk t : talks) {
                if (!sid.isEmpty() ? sid.equals(t.sid) : (!url.isEmpty() && url.equals(t.url))) {
                    hit = t;
                    break;
                }
            }
            if (hit == null) {
                if (!sid.isEmpty() && onServer != null && !onServer.contains(sid)) continue;
                hit = new Talk();
                hit.sid = sid;
                hit.name = b.optString("name", "");
                hit.url = url;
                hit.tab = b.optString("tab", tabs.get(0));
                hit.seen = 0;
                talks.add(hit);
            } else if (hit.url == null || hit.url.isEmpty()) {
                hit.url = url;
            }
            hit.pinned = b.optBoolean("pinned", false);
            hit.order = b.optLong("order", 0);
            hit.color = b.optInt("color", hit.color);
            hit.pkg = b.optString("pkg", "");
            if (hit.tab == null || hit.tab.isEmpty()) hit.tab = b.optString("tab", tabs.get(0));
            if (!tabs.contains(hit.tab)) tabs.add(hit.tab);
        }
        TalkStore.saveTabsQuiet(c, tabs);
        TalkStore.saveQuiet(c, talks);
    }

    // ------------------------------------------------------------------ メニューに出す

    public static String status(Context c) {
        SharedPreferences s = sp(c);
        if (!TalkStore.hasServer(c)) return "置き場につないでいないので、まだ控えていません";
        if (!s.getBoolean("ready", false)) return "置き場の控えを確かめています…";
        long at = s.getLong("pushedAt", 0);
        String line = at > 0 ? "最後に控えた日時 " + day(at, "M/d HH:mm") + "（" + s.getInt("count", 0) + "項目）"
                : "まだ控えていません（少しすると控えます）";
        String r = s.getString("restored", "");
        return r.isEmpty() ? line : line + "\nこのスマホ：" + r;
    }

    // ------------------------------------------------------------------ 通信

    private static String day(long ms, String pattern) {
        SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.JAPAN);
        f.setTimeZone(TimeZone.getTimeZone("Asia/Tokyo"));
        return f.format(new Date(ms));
    }

    private static String http(Context c, String method, String path, String body) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(TalkStore.serverUrl(c) + path).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Authorization", "Bearer " + TalkStore.serverToken(c));
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                OutputStream os = conn.getOutputStream();
                os.write(body.getBytes("UTF-8"));
                os.close();
            }
            int code = conn.getResponseCode();
            if (code < 200 || code > 299) return null;
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
