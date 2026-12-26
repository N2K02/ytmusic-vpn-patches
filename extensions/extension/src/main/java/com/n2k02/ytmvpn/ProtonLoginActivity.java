package com.n2k02.ytmvpn;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Shows the sign-in page of Proton. After the user signed in, the VPN is set up and turned on, and the
 * session is kept to update the servers.
 * No code is added to the page, and what is typed there is not read.
 */
public final class ProtonLoginActivity extends Activity {
    private static final int MAX_ATTEMPTS = 8;
    private static final long RETRY_MILLISECONDS = 3000;
    private static final String[] COOKIE_PATHS = {"/", "/api/", "/api/auth/refresh"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;
    private TextView status;
    private String userAgent;
    private String attemptedUid;
    private int attempts;
    private boolean busy;
    private volatile boolean closed;

    @SuppressLint("SetJavaScriptEnabled") // The page does not work without it.
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // Keeps the password out of screenshots and the recent apps.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        int space = Math.round(16 * getResources().getDisplayMetrics().density);

        status = Ui.text(this, "Sign in to Proton. The VPN sets itself up, and this app stays signed in to keep your servers up to date.", 14, Ui.TEXT_SECONDARY, false);
        status.setPadding(space, 0, space, space);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        userAgent = web.getSettings().getUserAgentString();
        web.setWebViewClient(new Client());

        LinearLayout page = Ui.page(this, "Proton VPN", this::finish);
        page.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(page);
        web.loadUrl(ProtonSession.LOGIN_URL);
    }

    @Override
    protected void onDestroy() {
        closed = true;
        handler.removeCallbacksAndMessages(null);
        web.destroy();
        super.onDestroy();
    }

    private final class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame() || ProtonSession.isProton(request.getUrl().toString())) return false;
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
            } catch (ActivityNotFoundException ex) {
                Log.e(VpnPatch.TAG, "No app for the link", ex);
            }
            return true;
        }

        /** Called in the background for every request. Only looks, and never changes one. */
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            ProtonSession session = ProtonSession.from(request.getUrl().toString(), request.getRequestHeaders());
            if (session != null && session.mayBeSignedIn) handler.post(() -> attempt(session));
            return null;
        }
    }

    private void attempt(ProtonSession session) {
        if (busy || closed) return;
        if (!session.uid.equals(attemptedUid)) {
            attemptedUid = session.uid;
            attempts = 0;
        }
        if (attempts++ >= MAX_ATTEMPTS) return;
        busy = true;
        new Thread(() -> {
            try {
                // The cookies of this path include all the others.
                ProtonAccount account = new ProtonAccount(session, userAgent,
                        CookieManager.getInstance().getCookie(session.api + "auth/refresh"), ProtonAccount.HTTP);
                int code = account.requestOnce("vpn/v2", null).code;
                // A page that is not signed in has a session too, which may not see the account.
                if (code == 401 || code == 403) {
                    handler.post(() -> tryAgain(session, null));
                    return;
                }
                if (closed) return;
                handler.post(() -> status.setText("Signed in. Setting up the VPN…"));
                List<ProtonSetup.Server> servers =
                        new ProtonSetup(account, NativeTunnel::proton).setUp(new VpnStore(this).load());
                handler.post(() -> finishSetup(session, account, servers));
            } catch (ProtonSetup.SetupException ex) {
                // Asking again does not change the answer.
                Log.e(VpnPatch.TAG, "Proton setup refused: " + ex.getMessage());
                handler.post(() -> {
                    attempts = MAX_ATTEMPTS;
                    busy = false;
                    status.setText("Proton could not set up the VPN: " + ex.getMessage()
                            + ". You can also create a WireGuard configuration in a browser and import it.");
                });
            } catch (Exception | LinkageError ex) {
                Log.e(VpnPatch.TAG, "Proton setup failure", ex);
                handler.post(() -> tryAgain(session, "Could not reach Proton. Trying again…"));
            }
        }, "N2K02 Proton setup").start();
    }

    /** The page signs in and stores its cookies in several steps, so the first try can be too early. */
    private void tryAgain(ProtonSession session, String message) {
        busy = false;
        if (message != null) {
            status.setText(attempts < MAX_ATTEMPTS ? message
                    : "Could not reach Proton. Check your connection and open this page again.");
        }
        handler.postDelayed(() -> attempt(session), RETRY_MILLISECONDS);
    }

    private void finishSetup(ProtonSession session, ProtonAccount account, List<ProtonSetup.Server> servers) {
        if (closed) return;
        VpnStore store = new VpnStore(this);
        boolean running = VpnPatch.isApplied();
        try {
            ProtonUpdater.apply(store, servers);
            store.saveAccount(account);
            store.setUpdated(System.currentTimeMillis());
        } catch (Exception ex) {
            Log.e(VpnPatch.TAG, "Save failure", ex);
            busy = false;
            attempts = MAX_ATTEMPTS;
            status.setText("The VPN could not be saved");
            return;
        }
        if (!account.canStaySignedIn()) Log.w(VpnPatch.TAG, "Proton gave no way to renew the session");
        store.setEnabled(true);
        clearBrowser(session);
        if (running) {
            Toast.makeText(this, "Signed in to Proton VPN", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Toast.makeText(this, "Proton VPN is ready. Restarting…", Toast.LENGTH_LONG).show();
        VpnPatch.restart(this);
    }

    /** The session is only kept encrypted, and not in the browser of the app as well. */
    private void clearBrowser(ProtonSession session) {
        web.stopLoading();
        web.loadUrl("about:blank"); // The page must not renew the session, which works only once.
        String origin = session.api.substring(0, session.api.length() - "/api/".length());
        CookieManager cookies = CookieManager.getInstance();
        String host = origin.substring("https://".length());
        String domain = host.substring(host.indexOf('.') + 1);
        for (String path : COOKIE_PATHS) {
            String stored = cookies.getCookie(origin + path);
            if (stored == null) continue;
            for (String cookie : stored.split(";")) {
                String expired = cookie.split("=", 2)[0].trim() + "=; Max-Age=0; Secure; Path=";
                for (String cookiePath : COOKIE_PATHS) {
                    cookies.setCookie(origin, expired + cookiePath);
                    cookies.setCookie(origin, expired + cookiePath + "; Domain=" + domain);
                }
            }
        }
        cookies.flush();
        WebStorage.getInstance().deleteOrigin(origin);
    }
}
