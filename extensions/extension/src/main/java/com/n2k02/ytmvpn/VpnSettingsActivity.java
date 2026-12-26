package com.n2k02.ytmvpn;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Opened from the VPN entry in the Morphe settings. */
public final class VpnSettingsActivity extends Activity implements VpnPage.Actions {
    private static final int PICK_CONFIG = 1;
    private static final int MAX_CONFIG_BYTES = 64 * 1024;
    private static final int CHECK_TIMEOUT_MILLISECONDS = 15_000;
    private static final long REFRESH_MILLISECONDS = 1000;
    /** Answers with the address that a website sees. The engine uses the same one through the VPN. */
    private static final String ADDRESS_URL = "https://www.cloudflare.com/cdn-cgi/trace";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refresh;
    private VpnStore store;
    private VpnList list = new VpnList();
    private VpnPage page;
    private String progress; // Set while something runs in the background.
    private boolean resumed;
    private VpnList.Vpn switchingTo; // Until it is known whether it works.
    private String measured; // The configuration whose response time was measured on this visit.

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new VpnStore(this);
        page = new VpnPage(this, this);
        setContentView(page.root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (progress == null) load();
        refresh();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        handler.removeCallbacks(refresh);
    }

    private void load() {
        try {
            list = store.load();
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Load failure", ex);
            message("Could not read the saved VPNs. Set them up again.");
        }
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        boolean applied = VpnPatch.isApplied();
        VpnPage.State state = new VpnPage.State();
        state.on = store.isEnabled();
        state.needsRestart = state.on != applied;
        state.vpns = list.all();
        state.protonServers = list.countProton();
        state.progress = progress;
        state.status = TunnelPolicy.describe(
                state.on, !state.vpns.isEmpty(), applied, applied ? VpnPatch.nativeStatus() : null);
        if (applied) {
            for (VpnList.Vpn vpn : state.vpns) if (isActive(vpn)) state.active = vpn;
        }
        if (switchingTo != null) finishSwitch(state);
        if (state.status.level == TunnelPolicy.Level.GOOD) {
            state.details = VpnDetails.parse(VpnPatch.nativeDetails(),
                    state.active == null ? null : state.active.name, state.active == null ? 0 : state.active.speed);
            if (state.active != null && progress == null && !state.active.config.equals(measured)) {
                measure(state.active);
            }
        }
        page.show(state);
        if (resumed) handler.postDelayed(refresh, REFRESH_MILLISECONDS);
    }

    /** Only a server that works becomes the first choice, so that the app does not open with a dead one. */
    private void finishSwitch(VpnPage.State state) {
        if (state.status.level != TunnelPolicy.Level.GOOD || state.active == null) return;
        VpnList.Vpn wanted = switchingTo;
        switchingTo = null;
        if (TunnelPolicy.switchFailed(wanted.config, state.active.config, state.status)) {
            Log.i(VpnPatch.TAG, wanted.name + " did not work, using " + state.active.name);
            list.setSpeed(wanted.config, VpnList.FAILED);
            message(VpnDetails.place(wanted.name) + " did not respond. Back on "
                    + VpnDetails.place(state.active.name) + ".");
        }
        list.prefer(state.active.config);
        save();
        state.vpns = list.all();
        for (VpnList.Vpn vpn : state.vpns) if (vpn.config.equals(state.active.config)) state.active = vpn;
    }

    private static boolean isActive(VpnList.Vpn vpn) {
        try {
            return NativeTunnel.isActive(vpn.config);
        } catch (LinkageError ex) {
            return false;
        }
    }

    private void measure(VpnList.Vpn vpn) {
        measured = vpn.config;
        inBackground(() -> {
            int speed = test(vpn);
            if (speed > 0) handler.post(() -> list.setSpeed(vpn.config, speed));
        });
    }

    private static int test(VpnList.Vpn vpn) {
        try {
            return NativeTunnel.test(vpn.config);
        } catch (LinkageError ex) {
            Log.e(VpnPatch.TAG, "Test failure", ex);
            return VpnList.FAILED;
        }
    }

    @Override
    public void back() {
        finish();
    }

    @Override
    public void turn(boolean on) {
        store.setEnabled(on);
        refresh();
    }

    @Override
    public void restart() {
        VpnPatch.restart(this);
    }

    @Override
    public void signIn() {
        startActivity(new Intent(this, ProtonLoginActivity.class));
    }

    @Override
    public void manageProton() {
        dialog().setTitle("Proton VPN")
                .setItems(new String[]{"Get new servers (sign in again)", "Remove Proton VPN"}, (dialog, which) -> {
                    if (which == 0) signIn();
                    else confirmRemoveProton();
                })
                .show();
    }

    private void confirmRemoveProton() {
        dialog().setTitle("Remove Proton VPN?")
                .setMessage("Its servers are removed from this app. You have to sign in to use them again.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Remove", (dialog, which) -> {
                    list.removeProton();
                    save();
                    refresh();
                })
                .show();
    }

    @Override
    public void reconnect() {
        for (VpnList.Vpn vpn : list.all()) {
            if (isActive(vpn)) {
                use(vpn);
                return;
            }
        }
    }

    @Override
    public void openServer(VpnList.Vpn vpn) {
        if (progress != null) return;
        boolean active = VpnPatch.isApplied() && isActive(vpn);
        String country = VpnDetails.country(vpn.name);
        dialog().setTitle(country == null ? vpn.name : country)
                .setItems(new String[]{active ? "Reconnect" : "Use this server", "Remove"}, (dialog, which) -> {
                    if (which == 0) {
                        use(vpn);
                    } else {
                        list.remove(vpn.config);
                        save();
                        refresh();
                    }
                })
                .show();
    }

    /** Switches at once if the VPN is running, or else turns it on. */
    private void use(VpnList.Vpn vpn) {
        measured = null;
        boolean switched = false;
        try {
            switched = VpnPatch.isApplied() && store.isEnabled() && NativeTunnel.use(vpn.config);
            if (switched) Log.i(VpnPatch.TAG, "Switching to " + vpn.name);
        } catch (LinkageError ex) {
            Log.e(VpnPatch.TAG, "Switch failure", ex);
        }
        if (switched) {
            switchingTo = vpn;
            refresh();
            return;
        }
        list.prefer(vpn.config);
        if (!save()) return;
        store.setEnabled(true);
        refresh();
        dialog().setMessage("Restart YouTube Music to use " + vpn.name + "?")
                .setNegativeButton("Later", null)
                .setPositiveButton("Restart", (dialog, which) -> restart())
                .show();
    }

    @Override
    public void checkAddress() {
        if (progress != null) return;
        progress = "Checking what websites see…";
        refresh();
        inBackground(() -> {
            String vpn;
            try {
                vpn = NativeTunnel.address();
            } catch (LinkageError ex) {
                vpn = null;
            }
            String result = VpnDetails.explainAddress(vpn, directAddress());
            handler.post(() -> {
                progress = null;
                refresh();
                if (gone()) return;
                dialog().setTitle("Address check").setMessage(result)
                        .setPositiveButton(android.R.string.ok, null).show();
            });
        });
    }

    /** This request deliberately does not use the VPN, to compare the two. */
    private static String directAddress() {
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(ADDRESS_URL).openConnection();
            try {
                connection.setConnectTimeout(CHECK_TIMEOUT_MILLISECONDS);
                connection.setReadTimeout(CHECK_TIMEOUT_MILLISECONDS);
                if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
                return VpnDetails.parseTrace(read(connection.getInputStream()));
            } finally {
                connection.disconnect();
            }
        } catch (IOException | RuntimeException ex) {
            Log.e(VpnPatch.TAG, "Address check failure", ex);
            return null;
        }
    }

    /** Tests one VPN at a time, as free plans often allow a single connection. */
    @Override
    public void findFastest() {
        if (progress != null || list.isEmpty()) return;
        List<VpnList.Vpn> vpns = list.all();
        progress = "Testing the servers…";
        refresh();
        inBackground(() -> {
            for (int i = 0; i < vpns.size(); i++) {
                VpnList.Vpn vpn = vpns.get(i);
                String step = "Testing " + vpn.name + " (" + (i + 1) + " of " + vpns.size() + ")…";
                handler.post(() -> {
                    progress = step;
                    if (resumed) refresh();
                });
                int speed = test(vpn);
                handler.post(() -> list.setSpeed(vpn.config, speed));
            }
            handler.post(this::finishTest);
        });
    }

    private void finishTest() {
        progress = null;
        if (!list.hasWorking()) {
            // Most likely the phone is offline, so the order is kept.
            save();
            refresh();
            message("No server responded. Check your connection.");
            return;
        }
        list.sortBest();
        save();
        refresh();
        if (gone()) return;
        VpnList.Vpn best = list.all().get(0);
        message(VpnDetails.place(best.name) + " is the fastest (" + best.speed + " ms)");
        if (VpnPatch.isApplied() && isActive(best)) return;
        use(best);
    }

    @Override
    public void importFiles() {
        if (progress != null) return;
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
        refresh();
        if (problem != null) message("Not imported. " + problem);
        else if (imported > 0) findFastest();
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
            VpnPatch.update(list);
            return true;
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Save failure", ex);
            message("Could not save the VPNs");
            return false;
        }
    }

    private String read(Uri uri) throws IOException {
        InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) throw new IOException("Cannot open the file");
        return read(in);
    }

    private static String read(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_CONFIG_BYTES) throw new IOException("Too large");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void inBackground(Runnable work) {
        new Thread(work, "N2K02 VPN page").start();
    }

    private boolean gone() {
        return isFinishing() || isDestroyed();
    }

    private AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this);
    }

    private void message(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
