package com.n2k02.ytmvpn;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.util.concurrent.atomic.AtomicInteger;

/** Follows a switch to another server to its end, even if the user leaves the page. */
final class VpnSwitch {
    private static final long POLL_MILLISECONDS = 250;
    private static final long TIMEOUT_MILLISECONDS = 90_000;
    private static final AtomicInteger latest = new AtomicInteger();

    private VpnSwitch() {
    }

    /** @return False if the VPN is not running, so that the app has to be restarted instead. */
    static boolean start(Context context, VpnList.Vpn wanted) {
        try {
            if (!VpnPatch.isApplied() || !NativeTunnel.use(wanted.config)) return false;
        } catch (LinkageError ex) {
            return false;
        }
        Log.i(VpnPatch.TAG, "Switching to " + wanted.name);
        Context app = context.getApplicationContext();
        int number = latest.incrementAndGet();
        new Thread(() -> {
            try {
                follow(app, wanted, number);
            } catch (Exception | LinkageError ex) {
                Log.e(VpnPatch.TAG, "Switch failure", ex);
            }
        }, "N2K02 VPN switch").start();
        return true;
    }

    /** Only a server that works is saved, so that the app does not open with a dead one. */
    private static void follow(Context context, VpnList.Vpn wanted, int number) throws Exception {
        VpnStore store = new VpnStore(context);
        for (long waited = 0; waited < TIMEOUT_MILLISECONDS; waited += POLL_MILLISECONDS) {
            Thread.sleep(POLL_MILLISECONDS);
            if (latest.get() != number) return; // Another one was chosen meanwhile.
            TunnelPolicy.Status status = TunnelPolicy.describe(true, true, true, VpnPatch.nativeStatus());
            if (status.level != TunnelPolicy.Level.GOOD) continue;
            VpnList.Vpn active = VpnPatch.active(store.load()); // Decrypts, so only when it can matter.
            if (active == null) continue;

            boolean failed = TunnelPolicy.switchFailed(wanted.config, active.config, status);
            VpnPatch.update(store.edit(list -> {
                if (failed) list.setSpeed(wanted.config, VpnList.FAILED);
                list.prefer(active.config);
            }));
            if (failed) {
                Log.i(VpnPatch.TAG, wanted.name + " did not work, using " + active.name);
                String text = VpnDetails.place(wanted.name) + " did not respond. Back on "
                        + VpnDetails.place(active.name) + ".";
                new Handler(Looper.getMainLooper()).post(
                        () -> Toast.makeText(context, text, Toast.LENGTH_LONG).show());
            }
            return;
        }
    }
}
