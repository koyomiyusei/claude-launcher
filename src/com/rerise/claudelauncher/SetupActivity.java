package com.rerise.claudelauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

/**
 * 置き場の設定を外から受け取る受け口（2026-12-05）。
 * 右腕ボードの「引き継ぎQR」を1回読めば、右腕トークもつながるようにするためのもの。
 *
 * 呼び方（右腕ボード側）：
 *   new Intent("com.rerise.claudelauncher.SETUP")
 *       .setPackage("com.rerise.claudelauncher")
 *       .putExtra("url", "https://…workers.dev")     // 置き場の住所
 *       .putExtra("token", "…")                      // 置き場の合言葉
 *   を startActivityForResult で開く（結果は RESULT_OK / RESULT_CANCELED）。
 *   "line"（「住所 合言葉」の1行）で渡してもよい。
 *
 * 外から設定を書き換えられる入口なので、**必ず本人に確認してから**保存する（勝手に別の置き場へ向けられないように）。
 */
public class SetupActivity extends Activity {

    public static final String ACTION = "com.rerise.claudelauncher.SETUP";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String url = in.getStringExtra("url");
        String token = in.getStringExtra("token");
        String line = in.getStringExtra("line");
        if ((url == null || token == null) && line != null) {
            String[] p = line.trim().split("\\s+");
            if (p.length >= 2) {
                url = p[0];
                token = p[1];
            }
        }
        if (url != null) {
            url = url.trim();
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        }
        if (token != null) token = token.trim();

        if (url == null || !url.startsWith("https://") || token == null || token.length() < 16) {
            Toast.makeText(this, "置き場の設定の形が違うので、受け取りませんでした", Toast.LENGTH_LONG).show();
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        if (url.equals(TalkStore.serverUrl(this)) && token.equals(TalkStore.serverToken(this))) {
            Toast.makeText(this, "右腕トークはもう置き場につながっています", Toast.LENGTH_SHORT).show();
            setResult(RESULT_OK);
            openTalks();
            return;
        }

        final String fUrl = url, fToken = token;
        String host = Uri.parse(url).getHost();
        String from = getCallingPackage();
        StringBuilder msg = new StringBuilder();
        msg.append("右腕ボードから置き場の設定が届きました。\n\n置き場：").append(host);
        if (from != null) msg.append("\n送り主：").append(from);
        if (TalkStore.hasServer(this)) {
            msg.append("\n\nいまの連携先（").append(Uri.parse(TalkStore.serverUrl(this)).getHost()).append("）から切り替わります。");
        }
        msg.append("\n\nこの内容でつなぎますか？");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("右腕トークを置き場につなぐ")
                .setMessage(msg.toString())
                .setCancelable(false)
                .setNegativeButton("やめる", (d, w) -> {
                    setResult(RESULT_CANCELED);
                    finish();
                })
                .setPositiveButton("つなぐ", (d, w) -> {
                    TalkStore.setServer(this, fUrl, fToken);
                    Push.forget(this);
                    Push.ensure(this);
                    setResult(RESULT_OK);
                    Toast.makeText(this, "つなぎました。トークと前のスマホの設定を取り込みます", Toast.LENGTH_LONG).show();
                    openTalks();
                })
                .show();
    }

    private void openTalks() {
        startActivity(new Intent(this, TalkActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        finish();
    }
}
