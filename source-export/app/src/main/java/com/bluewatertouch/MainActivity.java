package com.bluewatertouch;

import android.app.Activity;
import android.app.WallpaperManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

public class MainActivity extends Activity {
    private SharedPreferences prefs;
    private LinearLayout root;
    private static final int PICK_IMAGE = 41;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("water_settings", MODE_PRIVATE);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(26, 26, 26, 24);
        root.setBackgroundColor(Color.rgb(4, 25, 43));

        TextView title = new TextView(this);
        title.setText("BLUE WATER TOUCH 4.0");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);
        root.addView(title, params());

        TextView intro = new TextView(this);
        intro.setText("Version 4.0: real simulated water. Touch the photo to send waves across the surface.");
        intro.setTextColor(Color.rgb(190, 222, 238));
        intro.setTextSize(14);
        intro.setPadding(0, 14, 0, 18);
        root.addView(intro, params());

        addSlider("Wave size", "size", 35, 150, 85);
        addSlider("Wave strength", "strength", 20, 150, 90);
        addSlider("Wave speed", "speed", 20, 150, 75);
        addSlider("Water viscosity", "viscosity", 20, 150, 80);

        Button choose = button("Choose a background photo");
        choose.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.setType("image/*");
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, PICK_IMAGE);
        });
        root.addView(choose, buttonParams());

        Button apply = button("Preview / Apply live wallpaper");
        apply.setOnClickListener(v -> {
            Intent i = new Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER);
            i.putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                    new ComponentName(this, WaterWallpaperService.class));
            startActivity(i);
        });
        root.addView(apply, buttonParams());

        TextView note = new TextView(this);
        note.setText("Tip: after changing settings, reopen the wallpaper preview to see the latest values.");
        note.setTextColor(Color.rgb(150, 190, 210));
        note.setTextSize(12);
        note.setPadding(0, 18, 0, 0);
        root.addView(note, params());

        setContentView(root);
    }

    private void addSlider(String label, String key, int min, int max, int def) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        root.addView(t, params());

        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        int initial = prefs.getInt(key, def);
        bar.setProgress(Math.max(0, Math.min(max - min, initial - min)));
        t.setText(label + ": " + (bar.getProgress() + min));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar b, int p, boolean user) {
                int value = p + min;
                t.setText(label + ": " + value);
                prefs.edit().putInt(key, value).apply();
            }
            public void onStartTrackingTouch(SeekBar b) {}
            public void onStopTrackingTouch(SeekBar b) {}
        });
        root.addView(bar, params());
    }

    private Button button(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        return b;
    }

    private LinearLayout.LayoutParams params() {
        return new LinearLayout.LayoutParams(-1, -2);
    }

    private LinearLayout.LayoutParams buttonParams() {
        LinearLayout.LayoutParams p = params();
        p.topMargin = 10;
        return p;
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_IMAGE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            prefs.edit().putString("background_uri", uri.toString()).apply();
        }
    }
}
