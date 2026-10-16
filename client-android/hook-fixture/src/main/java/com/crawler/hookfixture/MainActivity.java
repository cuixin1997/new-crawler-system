package com.crawler.hookfixture;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** A small real OkHttp host process for testing libxposed injection. */
public final class MainActivity extends Activity {
    private static final String TAG = "HookFixture";
    private static final String REVERSE_URL = "http://127.0.0.1:8099/probe";
    private static final String HOST_ALIAS_URL = "http://10.0.2.2:8099/probe";

    private TextView result;
    private Button send;
    private Button sendFallback;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int space = (int) (20 * getResources().getDisplayMetrics().density);
        content.setPadding(space, space, space, space);

        TextView title = new TextView(this);
        title.setText("Vector / OkHttp HOOK 联调\n目标包名：" + getPackageName()
                + "\n默认：adb reverse → " + REVERSE_URL);
        title.setTextSize(18);
        content.addView(title);

        send = new Button(this);
        send.setText("发送 GET（adb reverse）");
        content.addView(send);

        sendFallback = new Button(this);
        sendFallback.setText("备用：发送 GET（10.0.2.2）");
        content.addView(sendFallback);

        result = new TextView(this);
        result.setText("等待请求。请先启动本机测试服务和执行器，执行 adb reverse，"
                + "再在 Vector 中勾选本 App 并重启本 App。若 reverse 不可用，可点备用按钮。");
        result.setTextIsSelectable(true);
        content.addView(result);
        setContentView(content);

        send.setOnClickListener(v -> sendProbe(REVERSE_URL));
        sendFallback.setOnClickListener(v -> sendProbe(HOST_ALIAS_URL));
    }

    private void sendProbe(String url) {
        send.setEnabled(false);
        sendFallback.setEnabled(false);
        result.setText("请求中：" + url);
        new Thread(() -> {
            String message;
            try {
                // Build inside the scoped process so OkHookModule can intercept Builder.build().
                OkHttpClient client = new OkHttpClient.Builder().build();
                Request request = new Request.Builder()
                        .url(url)
                        .header("X-Hook-Fixture", "vector-probe")
                        .build();
                try (Response response = client.newCall(request).execute()) {
                    ResponseBody body = response.body();
                    String text = body == null ? "" : body.string();
                    message = url + "\nHTTP " + response.code() + "\n" + text;
                }
                Log.i(TAG, message);
            } catch (IOException e) {
                message = url + "\n请求失败：" + e;
                Log.e(TAG, message, e);
            } catch (RuntimeException e) {
                message = url + "\n运行失败：" + e;
                Log.e(TAG, message, e);
            }
            String finalMessage = message;
            runOnUiThread(() -> {
                result.setText(finalMessage);
                send.setEnabled(true);
                sendFallback.setEnabled(true);
            });
        }, "hook-fixture-request").start();
    }
}
