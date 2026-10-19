package com.crawler.executor;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Color;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;
import org.json.JSONException;

/** Debug-only, non-exported raw-event screen for Instrumentation. Absent from release builds. */
public final class NativeControlsFixtureActivity extends Activity {
    private int downs, taps, longs, moves;
    private long downAt;
    private float startX, startY;

    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density); }
    private TextView label(String value, float size) {
        TextView view = new TextView(this);
        view.setText(value); view.setTextSize(size); view.setTextColor(Color.BLACK);
        view.setPadding(dp(4), dp(6), dp(4), dp(6));
        return view;
    }
    private static String encoded(String kind, Object... values) {
        try {
            JSONObject object = new JSONObject();
            for (int i = 0; i < values.length; i += 2) object.put((String) values[i], values[i + 1]);
            return kind + ":" + object;
        } catch (JSONException error) { throw new IllegalStateException(error); }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(28), dp(18), dp(14)); root.setBackgroundColor(Color.WHITE);
        root.addView(label("原生命令测试 中文搜索", 24));
        EditText input = new EditText(this);
        input.setHint("输入测试"); input.setSingleLine(true); input.setShowSoftInputOnFocus(false);
        input.setContentDescription("fixture-input");
        root.addView(input, new LinearLayout.LayoutParams(-1, dp(60)));
        Button button = new Button(this);
        button.setText("触屏验证按钮"); button.setTextSize(20); button.setAllCaps(false);
        button.setContentDescription("fixture-button");
        root.addView(button, new LinearLayout.LayoutParams(-1, dp(64)));
        TextView touch = label("TOUCH:{}", 14); touch.setContentDescription("touch-status");
        root.addView(touch, new LinearLayout.LayoutParams(-1, dp(100)));
        button.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) { downs++; downAt = event.getEventTime(); }
            else if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                if (event.getEventTime() - downAt >= 450) longs++; else taps++;
                touch.setText(encoded("TOUCH", "downs", downs, "taps", taps, "longs", longs,
                    "x", (int) event.getRawX(), "y", (int) event.getRawY(), "duration", event.getEventTime() - downAt));
            }
            return true;
        });
        TextView area = label("滑动区域 SWIPE", 24);
        area.setContentDescription("fixture-swipe"); area.setBackgroundColor(Color.rgb(220, 236, 252));
        root.addView(area, new LinearLayout.LayoutParams(-1, dp(190)));
        TextView swipe = label("SWIPE:{}", 14); swipe.setContentDescription("swipe-status");
        root.addView(swipe, new LinearLayout.LayoutParams(-1, dp(100)));
        area.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                startX = event.getRawX(); startY = event.getRawY(); moves = 0;
            } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE) moves++;
            else if (event.getActionMasked() == MotionEvent.ACTION_UP)
                swipe.setText(encoded("SWIPE", "moves", moves, "startX", (int) startX,
                    "startY", (int) startY, "endX", (int) event.getRawX(), "endY", (int) event.getRawY()));
            return true;
        });
        setContentView(root, new ViewGroup.LayoutParams(-1, -1));
    }
}
