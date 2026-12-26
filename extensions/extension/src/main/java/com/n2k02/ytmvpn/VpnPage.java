package com.n2k02.ytmvpn;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Draws the VPN page. Only offers what is useful in the current state. */
final class VpnPage {
    interface Actions {
        void back();

        void turn(boolean on);

        void restart();

        void signIn();

        void manageProton();

        void importFiles();

        void findFastest();

        void addCountry();

        void checkAddress();

        void reconnect();

        void openServer(VpnList.Vpn vpn);
    }

    static final class State {
        boolean on;
        /** Whether the VPN was turned on or off since the app started. */
        boolean needsRestart;
        TunnelPolicy.Status status;
        /** What is being done right now, or null. */
        String progress;
        List<VpnList.Vpn> vpns = new ArrayList<>();
        /** The VPN in use, or null. */
        VpnList.Vpn active;
        VpnList.Vpn favourite;
        int protonServers;
        /** Whether the servers of the Proton account can be updated. */
        boolean signedIn;
        /** When that was last done, in words. */
        String updated = "";
        Map<String, String> details = new HashMap<>();
    }

    final View root;
    private final Context context;
    private final Actions actions;
    private final View dot;
    private final TextView title;
    private final TextView place;
    private final TextView text;
    private final LinearLayout buttons;
    private final LinearLayout turn;
    private final Switch turnSwitch;
    private final LinearLayout sections;
    private final Map<String, TextView> values = new HashMap<>();
    private String shown = "";

    VpnPage(Context context, Actions actions) {
        this.context = context;
        this.actions = actions;
        LinearLayout page = Ui.page(context, "VPN", actions::back);
        LinearLayout content = Ui.column(context);
        content.setPadding(0, Ui.dp(context, 8), 0, Ui.dp(context, 24));

        LinearLayout card = Ui.column(context);
        int space = Ui.dp(context, 18);
        card.setPadding(space, space, space, space);
        card.setBackground(Ui.rounded(context, Ui.CARD, 18));
        LinearLayout heading = new LinearLayout(context);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(context);
        LinearLayout.LayoutParams dotSize = new LinearLayout.LayoutParams(Ui.dp(context, 12), Ui.dp(context, 12));
        dotSize.setMarginEnd(Ui.dp(context, 10));
        heading.addView(dot, dotSize);
        title = Ui.text(context, "", 22, Ui.TEXT, true);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        heading.addView(title);
        card.addView(heading, Ui.wide());
        place = Ui.text(context, "", 17, Ui.TEXT, false);
        place.setPadding(0, Ui.dp(context, 10), 0, 0);
        card.addView(place, Ui.wide());
        text = Ui.text(context, "", 14, Ui.TEXT_SECONDARY, false);
        text.setPadding(0, Ui.dp(context, 6), 0, 0);
        card.addView(text, Ui.wide());
        buttons = Ui.column(context);
        buttons.setPadding(0, Ui.dp(context, 16), 0, 0);
        card.addView(buttons, Ui.wide());
        LinearLayout.LayoutParams cardSize = Ui.wide();
        cardSize.setMargins(Ui.dp(context, 16), 0, Ui.dp(context, 16), Ui.dp(context, 8));
        content.addView(card, cardSize);

        turn = new LinearLayout(context);
        turn.setGravity(Gravity.CENTER_VERTICAL);
        turn.setPadding(Ui.dp(context, 16), 0, Ui.dp(context, 16), 0);
        turnSwitch = new Switch(context);
        turnSwitch.setText("Use VPN for YouTube Music");
        turnSwitch.setTextSize(16);
        turnSwitch.setTextColor(Ui.TEXT);
        turnSwitch.setMinHeight(Ui.dp(context, 56));
        int[][] states = {{android.R.attr.state_checked}, {}};
        turnSwitch.setThumbTintList(new ColorStateList(states, new int[]{Ui.TEXT, 0xFFBDBDBD}));
        turnSwitch.setTrackTintList(new ColorStateList(states, new int[]{Ui.GOOD, 0xFF616161}));
        turnSwitch.setOnClickListener(view -> actions.turn(turnSwitch.isChecked()));
        turn.addView(turnSwitch, Ui.wide());
        content.addView(turn, Ui.wide());

        sections = Ui.column(context);
        content.addView(sections, Ui.wide());

        ScrollView scroll = new ScrollView(context);
        scroll.addView(content);
        page.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root = page;
    }

    void show(State state) {
        boolean connected = state.status.level == TunnelPolicy.Level.GOOD;
        dot.setBackground(Ui.rounded(context, Ui.color(state.status.level), 6));
        set(title, state.status.title);
        String country = connected && state.active != null ? VpnDetails.country(state.active.name) : null;
        place.setVisibility(country == null ? View.GONE : View.VISIBLE);
        if (country != null) set(place, VpnDetails.flag(state.active.name) + "  " + country);
        set(text, state.progress != null ? state.progress : state.status.text);
        turn.setVisibility(state.vpns.isEmpty() ? View.GONE : View.VISIBLE);
        turnSwitch.setChecked(state.on);

        // Views are only built again when something other than a value changed, so that the page
        // does not jump or lose the focus every second.
        StringBuilder now = new StringBuilder();
        now.append(connected).append(state.needsRestart).append(state.protonServers).append(state.signedIn).append(state.updated).append(state.progress != null)
                .append(state.details.keySet());
        for (VpnList.Vpn vpn : state.vpns) now.append(vpn.name).append(vpn.speed).append(vpn == state.active).append(vpn == state.favourite);
        if (!now.toString().equals(shown)) {
            shown = now.toString();
            build(state, connected);
        }
        for (Map.Entry<String, String> detail : state.details.entrySet()) {
            TextView value = values.get(detail.getKey());
            if (value != null) set(value, detail.getValue());
        }
    }

    private void build(State state, boolean connected) {
        buttons.removeAllViews();
        sections.removeAllViews();
        values.clear();
        boolean idle = state.progress == null;

        if (state.needsRestart) buttons.addView(Ui.button(context, "Restart app", actions::restart), Ui.wide());
        else if (state.vpns.isEmpty()) {
            buttons.addView(Ui.button(context, "Sign in to Proton VPN", actions::signIn), Ui.wide());
        }
        buttons.setVisibility(buttons.getChildCount() == 0 ? View.GONE : View.VISIBLE);

        if (connected) {
            if (idle) {
                section("Privacy");
                row(Ui.Icon.SHIELD, "Check that I'm hidden", "Compares your real address with the one websites see",
                        actions::checkAddress);
                row(Ui.Icon.REFRESH, "Reconnect", "Try this if music stops loading", actions::reconnect);
            }
            section("Connection");
            for (String label : state.details.keySet()) detail(label);
        }

        if (!state.vpns.isEmpty()) {
            section("Servers");
            for (VpnList.Vpn vpn : state.vpns) {
                String country = VpnDetails.country(vpn.name);
                String about = VpnList.describe(vpn, vpn == state.active);
                sections.addView(Ui.row(context, Ui.Icon.SERVER, VpnDetails.flag(vpn.name),
                        (vpn == state.favourite ? "★ " : "") + VpnDetails.place(vpn.name),
                        country == null ? about : vpn.name.substring("Proton ".length()) + " · " + about,
                        () -> actions.openServer(vpn)), Ui.wide());
            }
            if (state.vpns.size() > 1 && idle) {
                row(Ui.Icon.SPEED, "Find the fastest server", state.favourite == null
                        ? "Tests all of them and switches" : "Your favourite is only left if it does not respond", actions::findFastest);
            }
        }

        if (!idle) return;
        if (state.signedIn && !state.vpns.isEmpty()) {
            row(Ui.Icon.ADD, "Add a country", "From the servers of your Proton plan", actions::addCountry);
        }
        section(state.vpns.isEmpty() ? "Other providers" : "Account");
        if (state.protonServers > 0) {
            row(Ui.Icon.PERSON, "Proton VPN", state.signedIn
                    ? "Signed in. Servers " + state.updated : "Sign in again to keep your servers up to date", actions::manageProton);
        } else if (!state.vpns.isEmpty()) {
            row(Ui.Icon.PERSON, "Sign in to Proton VPN", "Free, and sets itself up", actions::signIn);
        }
        row(Ui.Icon.FILE, "Import WireGuard files", "Use another VPN provider", actions::importFiles);

        TextView note = Ui.text(context, "Only YouTube Music uses this VPN. Google sign-in (MicroG) and casting "
                + "are not covered.", 13, Ui.TEXT_SECONDARY, false);
        note.setPadding(Ui.dp(context, 16), Ui.dp(context, 20), Ui.dp(context, 16), 0);
        sections.addView(note, Ui.wide());
    }

    private void section(String name) {
        sections.addView(Ui.section(context, name), Ui.wide());
    }

    private void row(Ui.Icon icon, String name, String summary, Runnable action) {
        sections.addView(Ui.row(context, icon, null, name, summary, action), Ui.wide());
    }

    private void detail(String label) {
        LinearLayout row = new LinearLayout(context);
        row.setPadding(Ui.dp(context, 16), Ui.dp(context, 7), Ui.dp(context, 16), Ui.dp(context, 7));
        row.addView(Ui.text(context, label, 15, Ui.TEXT_SECONDARY, false));
        TextView value = Ui.text(context, "", 15, Ui.TEXT, false);
        value.setGravity(Gravity.END);
        value.setPadding(Ui.dp(context, 16), 0, 0, 0);
        row.addView(value, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        values.put(label, value);
        sections.addView(row, Ui.wide());
    }

    private static void set(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }
}
