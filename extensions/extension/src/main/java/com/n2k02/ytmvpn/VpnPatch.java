/*
 * The way the Cronet proxy API is used is based on the Network proxy patch.
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/1823
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package com.n2k02.ytmvpn;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.util.Base64;
import android.util.Log;
import android.util.Pair;

import org.chromium.net.CronetEngine;
import org.chromium.net.Proxy;
import org.chromium.net.ProxyOptions;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Called by the code that the patch adds to YouTube Music. */
@SuppressWarnings("unused")
public final class VpnPatch {
    static final String TAG = "N2K02 VPN";
    private static final String USER = "app";
    private static final int DISALLOW_DIRECT = 0;
    private static final String CRASHES = "n2k02_vpn_crash";

    private static final String PASSWORD = randomPassword();
    private static Integer proxyPort; // The choice for this process, made once.

    private static final Proxy.HttpConnectCallback CALLBACK = new Proxy.HttpConnectCallback() {
        @Override
        public void onBeforeRequest(Proxy.HttpConnectCallback.Request request) {
            String credentials = Base64.encodeToString(
                    (USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            request.proceed(Collections.singletonList(
                    Pair.create("Proxy-Authorization", "Basic " + credentials)));
        }

        @Override
        public int onResponseReceived(List<?> responseHeaders, int statusCode) {
            return Proxy.HttpConnectCallback.RESPONSE_ACTION_PROCEED;
        }
    };

    private VpnPatch() {
    }

    /**
     * Injection point. Called before every network engine of the app is built.
     *
     * If the VPN is on and its proxy cannot be set, this throws, because an engine without the
     * proxy would connect directly.
     */
    public static void configure(CronetEngine.Builder builder) {
        int port = choosePort();
        if (port == TunnelPolicy.DIRECT) return;

        List<Proxy> proxies = new ArrayList<>(1);
        proxies.add(Proxy.createHttpProxy(Proxy.SCHEME_HTTP, "127.0.0.1", port, Runnable::run, CALLBACK));
        builder.setProxyOptions(proxyOptions(proxies));
    }

    /** The parameters differ between app versions. Neither form allows direct connections here. */
    private static ProxyOptions proxyOptions(List<Proxy> proxies) {
        try {
            return ProxyOptions.fromProxyList(proxies, DISALLOW_DIRECT);
        } catch (NoSuchMethodError ignored) {
            return ProxyOptions.fromProxyList(proxies);
        }
    }

    private static synchronized int choosePort() {
        if (proxyPort != null) return proxyPort;

        Context context = application();
        if (context == null) {
            // Too early to read the settings. Not remembered, so the next engine tries again.
            Log.e(TAG, "No application context, blocking this network engine");
            return TunnelPolicy.BLOCKED_PORT;
        }

        VpnStore store = new VpnStore(context);
        boolean enabled = store.isEnabled();
        boolean mainProcess = context.getPackageName().equals(processName());
        int port = 0;
        if (enabled && mainProcess) {
            try {
                String crashes = new File(context.getNoBackupFilesDir(), CRASHES).getPath();
                port = NativeTunnel.start(store.load().configs(), USER, PASSWORD, crashes);
                if (port > 0) {
                    watchNetwork(context, NativeTunnel::networkChanged);
                    ProtonUpdater.watch(context);
                }
            } catch (Exception | LinkageError ex) {
                Log.e(TAG, "Could not start the tunnel", ex);
            }
        }
        proxyPort = TunnelPolicy.proxyPort(enabled, mainProcess, port);
        return proxyPort;
    }

    /**
     * Without this the engine still finds a new network, but later. So it is no reason to fail.
     *
     * @param changed Called for the current network too.
     */
    static void watchNetwork(Context context, Runnable changed) {
        try {
            context.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onAvailable(Network network) {
                            changed.run();
                        }
                    });
        } catch (RuntimeException ex) {
            Log.w(TAG, "Could not watch the network", ex);
        }
    }

    /** Whether this process was started with the VPN on. */
    static boolean isApplied() {
        return choosePort() != TunnelPolicy.DIRECT;
    }

    static void restart(Activity activity) {
        Intent launch = activity.getPackageManager().getLaunchIntentForPackage(activity.getPackageName());
        if (launch != null) activity.startActivity(Intent.makeRestartActivityTask(launch.getComponent()));
        Runtime.getRuntime().exit(0);
    }

    /** Lets a running VPN know about added, removed and sorted servers. @return Whether it is running. */
    static boolean update(VpnList list) {
        try {
            return isApplied() && NativeTunnel.update(list.configs());
        } catch (LinkageError ex) {
            Log.e(TAG, "Update failure", ex);
            return false;
        }
    }

    /** @return The VPN in use, or null. */
    static VpnList.Vpn active(VpnList list) {
        try {
            for (VpnList.Vpn vpn : list.all()) if (NativeTunnel.isActive(vpn.config)) return vpn;
        } catch (LinkageError ex) {
            Log.e(TAG, "The engine is missing", ex);
        }
        return null;
    }

    static String nativeStatus() {
        try {
            return NativeTunnel.status();
        } catch (LinkageError ex) {
            return "error: the VPN engine is missing for this device";
        }
    }

    static String nativeDetails() {
        try {
            return NativeTunnel.details();
        } catch (LinkageError ex) {
            return "";
        }
    }

    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
    private static Context application() {
        try {
            return (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (ReflectiveOperationException ex) {
            Log.e(TAG, "currentApplication failure", ex);
            return null;
        }
    }

    private static String processName() {
        try (InputStream in = new FileInputStream("/proc/self/cmdline")) {
            byte[] buffer = new byte[256];
            int length = Math.max(in.read(buffer), 0);
            return new String(buffer, 0, length, StandardCharsets.UTF_8).replace("\0", "").trim();
        } catch (IOException ex) {
            return "";
        }
    }

    private static String randomPassword() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format("%02x", b));
        return text.toString();
    }
}
