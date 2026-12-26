package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 34, qualifiers = "w411dp-h914dp-xhdpi")
public class VpnPageTest {
    private final List<String> calls = new ArrayList<>();
    private final Activity activity = activity();
    private final VpnPage page = new VpnPage(activity, (VpnPage.Actions) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class[]{VpnPage.Actions.class}, (proxy, method, arguments) -> {
                calls.add(method.getName());
                return null;
            }));

    private static Activity activity() {
        Activity activity = Robolectric.buildActivity(Activity.class).create().get();
        activity.setTheme(android.R.style.Theme_DeviceDefault_NoActionBar);
        return activity;
    }

    private static VpnPage.State state(boolean on, String status, String... names) {
        VpnPage.State state = new VpnPage.State();
        VpnList list = new VpnList();
        for (String name : names) list.add(name, "config " + name);
        if (names.length > 0) list.setSpeed("config " + names[0], 240);
        state.vpns = list.all();
        state.protonServers = list.countProton();
        state.on = on;
        state.signedIn = names.length > 0;
        state.updated = "updated 5 h ago";
        state.status = TunnelPolicy.describe(on, names.length > 0, on, status);
        if (state.status.level == TunnelPolicy.Level.GOOD) {
            state.active = state.vpns.get(0);
            state.details = VpnDetails.parse(
                    "server=192.0.2.1:51820\nsince=754\nreceived=12300000\nsent=812000\nhandshake=42\n",
                    names[0], 240);
        }
        return state;
    }

    private static View find(View view, String text) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (view instanceof TextView && ((TextView) view).getText().toString().equals(text)) return view;
        if (!(view instanceof ViewGroup)) return null;
        for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            View found = find(((ViewGroup) view).getChildAt(i), text);
            if (found != null) return found;
        }
        return null;
    }

    private boolean shows(String text) {
        return find(page.root, text) != null;
    }

    private void tap(String text) {
        View view = find(page.root, text);
        assertNotNull(text, view);
        while (!view.hasOnClickListeners()) view = (View) view.getParent();
        view.performClick();
    }

    /** Also saves the page as a picture, in build/reports/vpn-page. */
    private void draw(String name) throws Exception {
        int width = activity.getResources().getDisplayMetrics().widthPixels;
        int height = Math.round(1180 * activity.getResources().getDisplayMetrics().density);
        page.root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        page.root.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        page.root.draw(new Canvas(bitmap));
        File file = new File("build/reports/vpn-page/" + name + ".png");
        assertTrue(file.getParentFile().isDirectory() || file.getParentFile().mkdirs());
        try (FileOutputStream out = new FileOutputStream(file)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    @Test
    public void connectedShowsToolsInsteadOfTheSignIn() throws Exception {
        page.show(state(true, "connected", "Proton JP-FREE#14", "Proton NL-FREE#235", "Proton US-FREE#74"));
        draw("connected");
        for (String text : new String[]{"Connected", "Check that I'm hidden", "Reconnect", "12 min", "12.3 MB",
                "240 ms (good)", "JP-FREE#14 · In use · 240 ms", "Netherlands", "Find the fastest server", "Add a country",
                "Proton VPN", "Signed in. Servers updated 5 h ago"}) {
            assertTrue(text, shows(text));
        }
        assertFalse(shows("Sign in to Proton VPN"));
        assertFalse(shows("Restart app"));

        for (String text : new String[]{"Check that I'm hidden", "Reconnect", "Find the fastest server", "Add a country",
                "Proton VPN", "Netherlands", "Import WireGuard files"}) tap(text);
        assertEquals("[checkAddress, reconnect, findFastest, addCountry, manageProton, openServer, importFiles]", calls.toString());
    }

    @Test
    public void marksTheFavourite() throws Exception {
        VpnPage.State state = state(true, "connected", "Proton JP-FREE#14", "Proton NL-FREE#235");
        page.show(state);
        assertTrue(shows("Netherlands"));
        state.favourite = state.vpns.get(1);
        page.show(state);
        draw("favourite");
        assertTrue(shows("★ Netherlands"));
    }

    @Test
    public void asksToSignInAgainWhenTheSessionEnded() {
        VpnPage.State state = state(true, "connected", "Proton JP-FREE#14");
        state.signedIn = false;
        page.show(state);
        assertTrue(shows("Sign in again to keep your servers up to date"));
        assertFalse(shows("Add a country"));
        // The VPN itself does not need the session.
        assertTrue(shows("Connected"));
    }

    @Test
    public void newUsersSeeTheSignInFirst() throws Exception {
        page.show(state(false, null));
        draw("not-set-up");
        assertTrue(shows("Not set up"));
        assertFalse(shows("Use VPN for YouTube Music"));
        assertFalse(shows("Connection"));
        assertFalse(shows("Servers"));
        tap("Sign in to Proton VPN");
        assertEquals("[signIn]", calls.toString());
    }

    @Test
    public void failuresHideTheConnection() throws Exception {
        page.show(state(true, "connected", "Proton JP-FREE#14"));
        page.show(state(true, "error: the VPN server does not respond", "Proton JP-FREE#14"));
        draw("not-connected");
        assertTrue(shows("Not connected"));
        assertFalse(shows("Connection"));
        assertFalse(shows("Check that I'm hidden"));
        assertTrue(shows("Japan"));
    }

    @Test
    public void offersARestartWhenNeeded() {
        VpnPage.State state = state(true, null, "Proton JP-FREE#14");
        state.needsRestart = true;
        state.status = TunnelPolicy.describe(true, true, false, null);
        page.show(state);
        tap("Restart app");
        assertEquals("[restart]", calls.toString());
    }

    @Test
    public void nothingElseCanBeStartedDuringATest() {
        VpnPage.State state = state(true, "connected", "Proton JP-FREE#14", "Home");
        state.progress = "Testing Home (2 of 2)…";
        page.show(state);
        assertTrue(shows("Testing Home (2 of 2)…"));
        for (String text : new String[]{"Find the fastest server", "Reconnect", "Proton VPN"}) assertFalse(text, shows(text));
    }

    @Test
    public void valuesChangeWithoutBuildingThePageAgain() {
        page.show(state(true, "connected", "Proton JP-FREE#14"));
        View before = find(page.root, "Reconnect");
        VpnPage.State later = state(true, "connected", "Proton JP-FREE#14");
        later.details.put("Connected for", "13 min");
        page.show(later);
        assertTrue(shows("13 min"));
        assertTrue(before == find(page.root, "Reconnect"));
    }

    /** The engine is missing here, as on a phone with an unsupported processor. */
    @Test
    public void theActivityOpensWithoutTheEngine() {
        VpnSettingsActivity settings = Robolectric.buildActivity(VpnSettingsActivity.class).create().start().resume().get();
        assertNotNull(find(settings.findViewById(android.R.id.content), "Not set up"));
    }
}
