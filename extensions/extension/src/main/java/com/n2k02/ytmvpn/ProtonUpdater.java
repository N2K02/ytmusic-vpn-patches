package com.n2k02.ytmvpn;

import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;

/** Keeps the Proton servers up to date while the app is open. */
final class ProtonUpdater {
    private static final long CHECK_MILLISECONDS = 60_000;
    /** Lets the app load first. */
    private static final long START_MILLISECONDS = 20_000;

    private static final Object LOCK = new Object();
    private static boolean watching;

    private interface Work<T> {
        T run(ProtonSetup setup) throws IOException, ProtonSetup.SetupException, GeneralSecurityException;
    }

    private ProtonUpdater() {
    }

    /** Updates once a day, and sooner when no server works. */
    static synchronized void watch(Context context) {
        if (watching) return;
        watching = true;
        VpnStore store = new VpnStore(context);
        Thread thread = new Thread(() -> {
            boolean wasDown = false;
            sleep(START_MILLISECONDS);
            while (true) {
                try {
                    boolean down = VpnPatch.nativeStatus().startsWith("error");
                    // One failure can be a moment without a signal.
                    boolean due = ProtonSetup.isDue(
                            System.currentTimeMillis(), store.updated(), store.tried(), down && wasDown);
                    wasDown = down;
                    if (due && store.isSignedIn()) update(store);
                } catch (Exception | LinkageError ex) {
                    Log.w(VpnPatch.TAG, "Could not update the servers: " + ex.getMessage());
                }
                sleep(CHECK_MILLISECONDS);
            }
        }, "N2K02 VPN updates");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    /** @return What was changed, to show it. */
    static String update(VpnStore store) throws IOException, ProtonSetup.SetupException, GeneralSecurityException {
        List<ProtonSetup.Server> servers = with(store, setup -> setup.refresh(store.load()));
        store.setUpdated(System.currentTimeMillis());
        if (servers.isEmpty()) return "Your servers are up to date";
        apply(store, servers);
        StringBuilder text = new StringBuilder("New servers: ");
        for (int i = 0; i < servers.size(); i++) {
            if (i > 0) text.append(", ");
            text.append(VpnDetails.place(servers.get(i).vpn.name));
        }
        return text.toString();
    }

    static List<String> countries(VpnStore store)
            throws IOException, ProtonSetup.SetupException, GeneralSecurityException {
        return with(store, ProtonSetup::countries);
    }

    /** @return The new server. */
    static VpnList.Vpn add(VpnStore store, String country)
            throws IOException, ProtonSetup.SetupException, GeneralSecurityException {
        List<ProtonSetup.Server> servers = with(store, setup -> setup.add(country, store.load()));
        if (servers.isEmpty()) throw new ProtonSetup.SetupException("no server was offered");
        apply(store, servers);
        return servers.get(0).vpn;
    }

    /** Ends the session at Proton if possible, and forgets it in any case. */
    static void signOut(VpnStore store) throws GeneralSecurityException, IOException {
        synchronized (LOCK) {
            try {
                ProtonAccount account = store.loadAccount();
                if (account != null) account.signOut();
            } catch (Exception ex) {
                Log.w(VpnPatch.TAG, "Could not end the Proton session: " + ex.getMessage());
            }
            store.saveAccount(null);
        }
    }

    static void apply(VpnStore store, List<ProtonSetup.Server> servers) throws GeneralSecurityException, IOException {
        for (ProtonSetup.Server server : servers) {
            Log.i(VpnPatch.TAG, "New server " + server.vpn.name
                    + (server.replaces.isEmpty() ? "" : " instead of " + server.replaces));
        }
        VpnPatch.update(store.edit(list -> ProtonSetup.apply(servers, list)));
    }

    /** One at a time, as a session can only be renewed once. */
    private static <T> T with(VpnStore store, Work<T> work)
            throws IOException, ProtonSetup.SetupException, GeneralSecurityException {
        synchronized (LOCK) {
            store.setTried(System.currentTimeMillis());
            ProtonAccount account = store.loadAccount();
            if (account == null) throw new ProtonAccount.SignedOutException("not signed in");
            account.setListener(renewed -> {
                try {
                    store.saveAccount(renewed);
                } catch (Exception ex) {
                    Log.e(VpnPatch.TAG, "Could not save the session", ex);
                }
            });
            try {
                return work.run(new ProtonSetup(account, NativeTunnel::proton));
            } catch (ProtonAccount.SignedOutException ex) {
                Log.w(VpnPatch.TAG, "Proton ended the session: " + ex.getMessage());
                store.saveAccount(null);
                throw ex;
            }
        }
    }

    private static void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException ignored) {
            // Nobody interrupts this thread.
        }
    }
}
