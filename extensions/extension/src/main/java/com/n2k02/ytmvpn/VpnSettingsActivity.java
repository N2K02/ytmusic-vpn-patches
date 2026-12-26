package com.n2k02.ytmvpn;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Opened from the VPN entry in the YouTube Music settings. */
public final class VpnSettingsActivity extends Activity {
    private static final int PICK_CONFIG = 1;
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final long REFRESH_MILLISECONDS = 1000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private VpnStore store;
    private Switch enabled;
    private TextView status;
    private Button restart;
    private Button remove;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("VPN");
        store = new VpnStore(this);
        int space = Math.round(16 * getResources().getDisplayMetrics().density);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(space, space, space, space);

        enabled = new Switch(this);
        enabled.setText("Use VPN for YouTube Music");
        enabled.setTextSize(18);
        enabled.setMinHeight(space * 3);
        enabled.setOnClickListener(view -> {
            store.setEnabled(enabled.isChecked());
            refresh();
        });
        page.addView(enabled, matchWidth());

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, space / 2, 0, space);
        page.addView(status, matchWidth());

        restart = button("Restart app", view -> restartApp());
        page.addView(restart, matchWidth());
        page.addView(button("Import WireGuard .conf", view -> pickConfig()), matchWidth());
        remove = button("Remove configuration", view -> confirmRemove());
        page.addView(remove, matchWidth());

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        boolean hasConfig = store.hasConfig();
        boolean on = store.isEnabled();
        boolean applied = VpnPatch.isApplied();
        enabled.setEnabled(hasConfig);
        enabled.setChecked(on);
        remove.setEnabled(hasConfig);
        restart.setVisibility(on != applied ? View.VISIBLE : View.GONE);
        status.setText(TunnelPolicy.describe(on, hasConfig, applied, applied ? VpnPatch.nativeStatus() : null));
        handler.postDelayed(refresh, REFRESH_MILLISECONDS);
    }

    private void pickConfig() {
        // .conf has no MIME type of its own.
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_CONFIG);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_CONFIG || result != RESULT_OK || data == null || data.getData() == null) return;
        try {
            String config = read(data.getData());
            String problem = NativeTunnel.validate(config);
            if (!problem.isEmpty()) {
                message("Cannot use this file: " + problem);
                return;
            }
            store.saveConfig(config);
            store.setEnabled(true);
            if (VpnPatch.isApplied()) {
                // The running tunnel still uses the previous configuration.
                restartApp();
                return;
            }
            refresh();
        } catch (Exception | LinkageError ex) {
            Log.e(VpnPatch.TAG, "Import failure", ex);
            message("Could not import the configuration");
        }
    }

    private String read(Uri uri) throws IOException {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("Cannot open the file");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_CONFIG_BYTES) throw new IOException("Too large for a configuration");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void confirmRemove() {
        new AlertDialog.Builder(this)
                .setMessage("Remove the VPN configuration? YouTube Music will connect directly after a restart.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    store.removeConfig();
                    refresh();
                })
                .show();
    }

    private void restartApp() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launch != null) startActivity(Intent.makeRestartActivityTask(launch.getComponent()));
        Runtime.getRuntime().exit(0);
    }

    private Button button(String text, View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(action);
        return button;
    }

    private static LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void message(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
