package com.example.hibro;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** The single settings screen. */
public class MainActivity extends Activity {

    static volatile boolean visible;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences settings;
    private TextView status;
    private Button overlayButton;
    private EditText apiKey;
    private EditText aiModel;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            status.setText(WakeService.status + "\n\n" + WakeService.lastExchange);
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = getSharedPreferences("settings", MODE_PRIVATE);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int gap = (int) (20 * getResources().getDisplayMetrics().density);
        page.setPadding(gap, gap, gap, gap);

        text(page, "Hi Bro", 30);
        status = text(page, "", 18);

        button(page, "Turn on", view -> turnOn());
        button(page, "Teach my voice", view -> {
            settings.edit().putBoolean("trained", false).apply();
            turnOn();
        });
        button(page, "Turn off", view -> stopService(new Intent(this, WakeService.class)));
        overlayButton = button(page, "Allow opening apps (display over other apps)",
                view -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()))));

        CheckBox screenOnly = new CheckBox(this);
        screenOnly.setText("Listen only while the screen is on (saves battery)");
        screenOnly.setChecked(settings.getBoolean("screenOnly", false));
        screenOnly.setOnCheckedChangeListener((box, checked) ->
                settings.edit().putBoolean("screenOnly", checked).apply());
        page.addView(screenOnly);

        CheckBox onlyMe = new CheckBox(this);
        onlyMe.setText("Only obey my voice");
        onlyMe.setChecked(settings.getBoolean("onlyMe", true));
        onlyMe.setOnCheckedChangeListener((box, checked) ->
                settings.edit().putBoolean("onlyMe", checked).apply());
        page.addView(onlyMe);

        text(page, "Gemini API key (optional, for general questions)", 14);
        apiKey = field(page, settings.getString("apiKey", ""), "Paste your key here",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        text(page, "AI model (leave empty for the default)", 14);
        aiModel = field(page, settings.getString("aiModel", ""), "gemini-3.5-flash-lite",
                InputType.TYPE_CLASS_TEXT);

        text(page, "\nSay \"hi bro\", wait for the beep, then try:\n"
                + "• what time is it\n"
                + "• open YouTube / open WhatsApp\n"
                + "• turn on the torch\n"
                + "• set a timer for five minutes\n"
                + "• set an alarm for six thirty a m\n"
                + "• call (say the digits)\n"
                + "• play … / search … / navigate to …\n"
                + "• stop listening (turns the mic off)", 15);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);
    }

    private TextView text(LinearLayout parent, String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, String label, View.OnClickListener action) {
        Button view = new Button(this);
        view.setText(label);
        view.setOnClickListener(action);
        parent.addView(view);
        return view;
    }

    private EditText field(LinearLayout parent, String value, String hint, int type) {
        EditText view = new EditText(this);
        view.setInputType(type);
        view.setText(value);
        view.setHint(hint);
        parent.addView(view);
        return view;
    }

    private void save() {
        settings.edit()
                .putString("apiKey", apiKey.getText().toString().trim())
                .putString("aiModel", aiModel.getText().toString().trim())
                .apply();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void turnOn() {
        save();
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            String[] wanted = Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{Manifest.permission.RECORD_AUDIO};
            requestPermissions(wanted, 1);
            return;
        }
        Intent service = new Intent(this, WakeService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(service);
        } else {
            startService(service);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        if (granted(Manifest.permission.RECORD_AUDIO)) {
            turnOn();
        } else {
            Toast.makeText(this, "Hi Bro needs the microphone. Allow it in app settings.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        overlayButton.setVisibility(Settings.canDrawOverlays(this) ? View.GONE : View.VISIBLE);
        handler.post(refresh);
    }

    @Override
    protected void onPause() {
        visible = false;
        handler.removeCallbacks(refresh);
        save();
        super.onPause();
    }
}
