package com.volcel.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

public class MainActivity extends Activity {
    private TextView statusView;
    private Switch enableSwitch;
    private Button settingsButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = dp(24);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Volcel");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusView.setPadding(0, dp(8), 0, dp(24));
        root.addView(statusView);

        SharedPreferences prefs = getSharedPreferences(VolcelService.PREFS, MODE_PRIVATE);
        enableSwitch = new Switch(this);
        enableSwitch.setText("Accelerate held volume keys");
        enableSwitch.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        enableSwitch.setMinHeight(dp(48));
        enableSwitch.setChecked(prefs.getBoolean(VolcelService.KEY_ENABLED, true));
        enableSwitch.setOnCheckedChangeListener((btn, checked) -> {
            prefs.edit().putBoolean(VolcelService.KEY_ENABLED, checked).apply();
            refreshStatus();
        });
        root.addView(enableSwitch);

        TextView curve = new TextView(this);
        curve.setText("Tap: 1 / 150 step\nHold 0.21s+: FrameLock-33ms-Gear6 (15 → 182 steps/sec, 0↔150 in 1.6s, instant stop)\nScreen off: keeps safe 1 / 150 Sound Assistant steps");
        curve.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        curve.setLineSpacing(dp(4), 1.0f);
        curve.setPadding(0, dp(20), 0, dp(24));
        root.addView(curve);

        settingsButton = new Button(this);
        settingsButton.setText("Open Accessibility Settings");
        settingsButton.setMinHeight(dp(48));
        settingsButton.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(settingsButton, btnLp);

        scroll.addView(root);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void refreshStatus() {
        boolean serviceOn = isServiceEnabled();
        boolean prefOn = enableSwitch.isChecked();
        if (!serviceOn) {
            statusView.setText("Accessibility service is OFF — enable Volcel in Accessibility Settings.");
        } else if (!prefOn) {
            statusView.setText("Paused — volume keys use standard 1 / 150 speed.");
        } else {
            statusView.setText("Active — single tap is 1 / 150, holding accelerates.");
        }
    }

    private boolean isServiceEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) return false;
        String pkg = getPackageName();
        return enabled.contains(pkg + "/." + VolcelService.class.getSimpleName())
                || enabled.contains(pkg + "/" + VolcelService.class.getName());
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
