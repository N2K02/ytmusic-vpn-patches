package com.n2k02.ytmvpn;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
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
import java.util.ArrayList;
import java.util.List;

/** Opened from the VPN entry in the YouTube Music settings. */
public final class VpnSettingsActivity extends Activity {
    private static final int PICK_CONFIG = 1;
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final long REFRESH_MILLISECONDS = 1000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    /** Proton VPN offers WireGuard files for its free plan, which needs an account. */
    private static final String FREE_VPN_URL = "https://account.protonvpn.com/downloads";

    private VpnStore store;
    private VpnList list = new VpnList();
    private LinearLayout rows;
    private Button find;
    private boolean testing;
    private boolean resumed;
    private Switch enabled;
    private TextView status;
    private Button restart;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("VPN");
        store = new VpnStore(this);
        try {
            list = store.load();
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Load failure", ex);
            message("Could not read the saved VPNs. Import them again.");
        }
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
        find = button("Find the best VPN", view -> findBest());
        page.addView(find, matchWidth());
        page.addView(button("Get a free VPN (Proton)", view -> openFreeVpn()), matchWidth());
        page.addView(button("Import WireGuard .conf files", view -> pickConfigs()), matchWidth());
        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, space, 0, 0);
        page.addView(rows, matchWidth());

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        showRows();
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        handler.removeCallbacks(refresh);
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        boolean hasConfig = !list.isEmpty();
        boolean on = store.isEnabled();
        boolean applied = VpnPatch.isApplied();
        enabled.setEnabled(hasConfig);
        enabled.setChecked(on);
        find.setEnabled(hasConfig && !testing);
        restart.setVisibility(on != applied ? View.VISIBLE : View.GONE);
        if (!testing) {
            status.setText(TunnelPolicy.describe(on, hasConfig, applied, applied ? VpnPatch.nativeStatus() : null));
        }
        if (resumed) handler.postDelayed(refresh, REFRESH_MILLISECONDS);
    }

    private void showRows() {
        rows.removeAllViews();
        boolean applied = VpnPatch.isApplied();
        for (VpnList.Vpn vpn : list.all()) {
            boolean active = applied && isActive(vpn);
            rows.addView(button(VpnList.describe(vpn, active), view -> showActions(vpn)), matchWidth());
        }
    }

    private static boolean isActive(VpnList.Vpn vpn) {
        try {
            return NativeTunnel.isActive(vpn.config);
        } catch (LinkageError ex) {
            return false;
        }
    }

    private void showActions(VpnList.Vpn vpn) {
        if (testing) return;
        new AlertDialog.Builder(this)
                .setTitle(vpn.name)
                .setItems(new String[]{"Use this VPN", "Remove"}, (dialog, which) -> {
                    if (which == 0) {
                        list.prefer(vpn.config);
                        saveAndUse();
                    } else {
                        list.remove(vpn.config);
                        save();
                        showRows();
                        refresh();
                    }
                })
                .show();
    }

    /** Tests one VPN at a time, as free plans often allow a single connection. */
    private void findBest() {
        if (testing || list.isEmpty()) return;
        testing = true;
        refresh();
        List<VpnList.Vpn> vpns = list.all();
        new Thread(() -> {
            for (int i = 0; i < vpns.size(); i++) {
                VpnList.Vpn vpn = vpns.get(i);
                String progress = "Testing " + vpn.name + " (" + (i + 1) + " of " + vpns.size() + ")";
                handler.post(() -> status.setText(progress));
                int speed;
                try {
                    speed = NativeTunnel.test(vpn.config);
                } catch (LinkageError ex) {
                    Log.e(VpnPatch.TAG, "Test failure", ex);
                    speed = VpnList.FAILED;
                }
                int result = speed;
                handler.post(() -> {
                    list.setSpeed(vpn.config, result);
                    showRows();
                });
            }
            handler.post(this::finishTest);
        }, "N2K02 VPN test").start();
    }

    private void finishTest() {
        testing = false;
        if (!list.hasWorking()) {
            // Most likely the phone is offline, so the order is kept.
            save();
            refresh();
            message("No VPN responded. Check your connection.");
            return;
        }
        list.sortBest();
        VpnList.Vpn best = list.all().get(0);
        save();
        showRows();
        refresh();
        if (isFinishing() || isDestroyed()) return;
        if (VpnPatch.isApplied() && isActive(best)) {
            message(best.name + " is the fastest and already in use");
            return;
        }
        new AlertDialog.Builder(this)
                .setMessage(best.name + " is the fastest (" + best.speed + " ms). Restart the app to use it?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Restart", (dialog, which) -> saveAndUse())
                .show();
    }

    private void openFreeVpn() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(FREE_VPN_URL)));
        } catch (ActivityNotFoundException ex) {
            message("No browser found. Open " + FREE_VPN_URL);
        }
    }

    private void pickConfigs() {
        if (testing) return;
        // .conf has no MIME type of its own.
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK_CONFIG);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_CONFIG || result != RESULT_OK || data == null) return;

        List<Uri> files = new ArrayList<>();
        ClipData several = data.getClipData();
        if (several != null) {
            for (int i = 0; i < several.getItemCount(); i++) files.add(several.getItemAt(i).getUri());
        } else if (data.getData() != null) {
            files.add(data.getData());
        }

        int imported = 0;
        String problem = null;
        for (Uri file : files) {
            String name = fileName(file);
            try {
                String config = read(file);
                String reason = NativeTunnel.validate(config);
                if (reason.isEmpty()) {
                    list.add(name, config);
                    imported++;
                } else {
                    problem = name + ": " + reason;
                }
            } catch (IOException | RuntimeException | LinkageError ex) {
                Log.e(VpnPatch.TAG, "Import failure", ex);
                problem = name + ": could not be read";
            }
        }
        if (imported > 0) save();
        showRows();
        refresh();
        if (problem != null) message("Not imported. " + problem);
        else if (imported > 0) findBest();
    }

    private String fileName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) return cursor.getString(0);
        } catch (RuntimeException ex) {
            Log.e(VpnPatch.TAG, "File name failure", ex);
        }
        return "VPN";
    }

    private boolean save() {
        try {
            store.save(list);
            return true;
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Save failure", ex);
            message("Could not save the VPNs");
            return false;
        }
    }

    private void saveAndUse() {
        if (!save()) return;
        store.setEnabled(true);
        restartApp();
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
