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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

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
    private int revision = -1; // Of the list below.
    private VpnList list = new VpnList();
    private VpnPage page;
    private String progress; // Set while something runs in the background.
    private boolean resumed;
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
            revision = VpnStore.revision();
            list = store.load();
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Load failure", ex);
            message("Could not read the saved VPNs. Set them up again.");
        }
    }

    private void refresh() {
        handler.removeCallbacks(refresh);
        if (revision != VpnStore.revision()) load();
        boolean applied = VpnPatch.isApplied();
        VpnPage.State state = new VpnPage.State();
        state.on = store.isEnabled();
        state.needsRestart = state.on != applied;
        state.vpns = list.all();
        state.favourite = list.favourite();
        state.protonServers = list.countProton();
        state.signedIn = store.isSignedIn();
        state.updated = ProtonSetup.describeUpdate(System.currentTimeMillis(), store.updated());
        state.progress = progress;
        state.status = TunnelPolicy.describe(
                state.on, !state.vpns.isEmpty(), applied, applied ? VpnPatch.nativeStatus() : null);
        if (applied) state.active = VpnPatch.active(list);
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

    private void measure(VpnList.Vpn vpn) {
        measured = vpn.config;
        inBackground(() -> {
            int speed = test(vpn);
            if (speed > 0) edit(saved -> saved.setSpeed(vpn.config, speed));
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
        String first = store.isSignedIn() ? "Update servers now" : "Sign in again";
        dialog().setTitle("Proton VPN")
                .setItems(new String[]{first, "Sign out and remove"}, (dialog, which) -> {
                    if (which == 1) confirmRemoveProton();
                    else if (store.isSignedIn()) updateServers();
                    else signIn();
                })
                .show();
    }

    private void confirmRemoveProton() {
        dialog().setTitle("Sign out of Proton VPN?")
                .setMessage("Its servers are removed from this app. You have to sign in to use them again.")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("Sign out", (dialog, which) -> {
                    update(VpnList::removeProton);
                    inBackground(() -> {
                        try {
                            ProtonUpdater.signOut(store);
                        } catch (Exception ex) {
                            Log.e(VpnPatch.TAG, "Sign out failure", ex);
                        }
                        handler.post(this::refresh);
                    });
                })
                .show();
    }

    /** Runs something that asks Proton, and shows the result or why it failed. */
    private void askProton(String step, Callable<Runnable> work) {
        if (progress != null) return;
        progress = step;
        refresh();
        inBackground(() -> {
            Runnable next;
            try {
                next = work.call();
            } catch (ProtonAccount.SignedOutException ex) {
                next = () -> message("Proton ended the session. Sign in again.");
            } catch (ProtonSetup.SetupException ex) {
                next = () -> message("Proton answered: " + ex.getMessage());
            } catch (Exception | LinkageError ex) {
                Log.e(VpnPatch.TAG, "Proton failure", ex);
                next = () -> message("Could not reach Proton. Check your connection.");
            }
            Runnable result = next;
            handler.post(() -> {
                progress = null;
                refresh();
                if (!gone()) result.run();
            });
        });
    }

    private void updateServers() {
        askProton("Updating the servers…", () -> {
            String result = ProtonUpdater.update(store);
            return () -> message(result);
        });
    }

    @Override
    public void addCountry() {
        askProton("Looking for countries…", () -> {
            List<String> codes = ProtonUpdater.countries(store);
            return () -> chooseCountry(codes);
        });
    }

    private void chooseCountry(List<String> codes) {
        String[] names = new String[codes.size()];
        for (int i = 0; i < names.length; i++) {
            String country = VpnDetails.countryOfCode(codes.get(i));
            names[i] = VpnDetails.flagOfCode(codes.get(i)) + "  " + (country == null ? codes.get(i) : country);
        }
        dialog().setTitle("Add a country")
                .setItems(names, (dialog, which) -> askProton("Adding a server…", () -> {
                    VpnList.Vpn added = ProtonUpdater.add(store, codes.get(which));
                    return () -> use(added);
                }))
                .show();
    }

    @Override
    public void reconnect() {
        VpnList.Vpn active = VpnPatch.active(list);
        if (active != null) use(active);
    }

    @Override
    public void openServer(VpnList.Vpn vpn) {
        if (progress != null) return;
        VpnList.Vpn active = VpnPatch.isApplied() ? VpnPatch.active(list) : null;
        boolean favourite = list.isFavourite(vpn);
        dialog().setTitle(VpnDetails.place(vpn.name))
                .setItems(new String[]{active == vpn ? "Reconnect" : "Use this server",
                        favourite ? "Remove from favourite" : "★ Make favourite", "Remove"}, (dialog, which) -> {
                    if (which == 0) {
                        use(vpn);
                    } else if (which == 1) {
                        update(saved -> saved.setFavourite(favourite ? null : vpn.config));
                        if (!favourite) message("The app now always starts with " + VpnDetails.place(vpn.name));
                    } else {
                        update(saved -> saved.remove(vpn.config));
                    }
                })
                .show();
    }

    /** Switches at once if the VPN is running, or else turns it on. */
    private void use(VpnList.Vpn vpn) {
        measured = null;
        if (store.isEnabled() && VpnSwitch.start(this, vpn)) {
            refresh();
            return;
        }
        if (!update(saved -> saved.prefer(vpn.config))) return;
        store.setEnabled(true);
        refresh();
        dialog().setMessage("Restart YouTube Music to use " + VpnDetails.place(vpn.name) + "?")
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
            Map<String, Integer> speeds = new HashMap<>();
            for (int i = 0; i < vpns.size(); i++) {
                VpnList.Vpn vpn = vpns.get(i);
                String step = "Testing " + VpnDetails.place(vpn.name) + " (" + (i + 1) + " of " + vpns.size() + ")…";
                handler.post(() -> {
                    progress = step;
                    if (resumed) refresh();
                });
                speeds.put(vpn.config, test(vpn));
            }
            edit(saved -> {
                for (Map.Entry<String, Integer> speed : speeds.entrySet()) saved.setSpeed(speed.getKey(), speed.getValue());
                saved.finishTest();
            });
            handler.post(this::finishTest);
        });
    }

    private void finishTest() {
        progress = null;
        refresh();
        VpnList.Vpn fastest = list.fastest();
        if (fastest == null) {
            // Most likely the phone is offline.
            message("No server responded. Check your connection.");
            return;
        }
        if (gone()) return;
        VpnList.Vpn best = list.bestChoice();
        message(VpnDetails.place(fastest.name) + " is the fastest (" + fastest.speed + " ms)"
                + (best == fastest ? "" : ". Your favourite stays in use."));
        if (VpnPatch.isApplied() && VpnPatch.active(list) == best) return;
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
                    if (edit(saved -> saved.add(name, config))) imported++;
                    else problem = name + ": could not be saved";
                } else {
                    problem = name + ": " + reason;
                }
            } catch (IOException | RuntimeException | LinkageError ex) {
                Log.e(VpnPatch.TAG, "Import failure", ex);
                problem = name + ": could not be read";
            }
        }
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

    /** Can be called in the background. The page shows the change when it refreshes. */
    private boolean edit(Consumer<VpnList> change) {
        try {
            VpnPatch.update(store.edit(change));
            return true;
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Save failure", ex);
            return false;
        }
    }

    private boolean update(Consumer<VpnList> change) {
        boolean saved = edit(change);
        if (!saved) message("Could not save the VPNs");
        refresh();
        return saved;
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
