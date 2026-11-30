package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;

import org.json.JSONException;
import org.json.JSONObject;

/** Handles onboarding transitions on the main thread. The bridge runs each handshake off-thread. */
final class OrbitOnboarding {
    static final String TERMUX_PACKAGE = "com.termux";
    private static final String COMPLETE = "onboarding_complete";

    enum State { CHECKING, NEEDS_SETUP, WAITING_PAIR, VALIDATING_HANDSHAKE, PAIRED, ERROR }

    interface Listener {
        void changed(State state, boolean termuxInstalled, String message);
    }

    private static final class Pairing {
        final int port;
        final String token;

        Pairing(String port, String token) {
            if (port == null || !port.matches("[0-9]{1,5}"))
                throw new IllegalArgumentException(localized(R.string.enter_a_local_port_from_1_to));
            this.port = Integer.parseInt(port);
            if (this.port < 1 || this.port > 65535)
                throw new IllegalArgumentException(localized(R.string.enter_a_local_port_from_1_to));
            if (!OrbitAssistantBridge.validToken(token))
                throw new IllegalArgumentException(localized(R.string.the_pairing_token_is_missing_or_has));
            this.token = token;
        }
    }

    private final PackageManager packages;
    private final OrbitAssistantBridge bridge;
    private final Listener listener;
    private State state = State.CHECKING;
    private String message = "";
    private int attempt;
    private Pairing pending;

    OrbitOnboarding(Context context, Listener listener) {
        packages = context.getPackageManager();
        bridge = OrbitAssistantBridge.get(context);
        this.listener = listener;
    }

    boolean termuxInstalled() {
        try {
            packages.getPackageInfo(TERMUX_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException error) {
            return false;
        }
    }

    void refresh() {
        listener.changed(state, termuxInstalled(), message);
    }

    void checkSaved(boolean manual) {
        int current = ++attempt;
        update(manual ? State.VALIDATING_HANDSHAKE : State.CHECKING, localized(R.string.checking_saved_connection));
        if (!bridge.configured()) {
            update(manual ? State.ERROR : State.NEEDS_SETUP, termuxInstalled()
                    ? localized(R.string.no_pairings_saved) : localized(R.string.termux_not_installed_install_termux_to_configure));
            return;
        }
        bridge.checkPairing(new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (current != attempt) return;
                update(State.PAIRED, localized(R.string.bridge_authenticated_and_ready_at_the_door) + bridge.port() + ".");
            }
            @Override public void failure(String reason) {
                if (current == attempt) update(manual ? State.ERROR : State.NEEDS_SETUP, reason);
            }
        });
    }

    static boolean isPairLink(Uri uri) {
        return uri != null && "orbita".equals(uri.getScheme()) && "pair".equals(uri.getHost());
    }

    void receive(Uri uri) {
        try {
            if (!isPairLink(uri) || !"pair".equals(uri.getEncodedAuthority())
                    || !(uri.getPath() == null || uri.getPath().isEmpty() || "/".equals(uri.getPath()))
                    || uri.getFragment() != null
                    || uri.getQueryParameters("port").size() > 1 || uri.getQueryParameters("token").size() > 1)
                throw new IllegalArgumentException(localized(R.string.invalid_orbita_pair_link));
            validate(new Pairing(uri.getQueryParameter("port"), uri.getQueryParameter("token")));
        } catch (IllegalArgumentException error) {
            failInput(error.getMessage());
        }
    }

    void testConnection(String fallback) {
        String input = fallback.trim();
        if (input.startsWith("{")) {
            try {
                JSONObject json = new JSONObject(input);
                String port = json.optString("port", Integer.toString(OrbitAssistantBridge.DEFAULT_PORT));
                if (json.has("url")) {
                    Uri url = Uri.parse(json.getString("url"));
                    if (!"http".equals(url.getScheme()) || !"127.0.0.1".equals(url.getHost()))
                        throw new IllegalArgumentException(localized(R.string.the_json_must_point_to_127_0));
                    port = Integer.toString(url.getPort());
                }
                validate(new Pairing(port, json.optString("token", null)));
            } catch (JSONException error) {
                failInput(localized(R.string.invalid_pairing_json));
            } catch (IllegalArgumentException error) {
                failInput(error.getMessage());
            }
        } else if (!input.isEmpty()) {
            receive(Uri.parse(input));
        } else if (pending != null) {
            validate(pending);
        } else {
            checkSaved(true);
        }
    }

    void waiting() {
        update(State.WAITING_PAIR, localized(R.string.run_the_command_on_termux_and_wait));
    }

    void termuxUnavailable() {
        update(State.ERROR, termuxInstalled()
                ? localized(R.string.android_was_unable_to_open_termux) : localized(R.string.termux_not_installed));
    }

    boolean complete() {
        if (state != State.PAIRED) return false;
        bridge.preferences().edit().putBoolean(COMPLETE, true).apply();
        return true;
    }

    boolean completedBefore() {
        return bridge.configured() && bridge.preferences().getBoolean(COMPLETE, false);
    }

    void fileError() { failInput(localized(R.string.unable_to_read_pairing_file_json)); }

    void reset() {
        ++attempt;
        pending = null;
        bridge.preferences().edit().remove(COMPLETE).apply();
        if (bridge.resetPairing()) update(State.NEEDS_SETUP, localized(R.string.clean_matchmaking_in_this_app));
        else update(State.ERROR, localized(R.string.android_was_unable_to_record_the_pairing));
    }

    private void validate(Pairing pairing) {
        int current = ++attempt;
        pending = pairing;
        update(State.VALIDATING_HANDSHAKE, localized(R.string.authenticating_the_bridge_on_the_port) + pairing.port + "…");
        bridge.pair(pairing.port, pairing.token, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (current != attempt) return;
                pending = null;
                update(State.PAIRED, localized(R.string.authenticated_bridge_and_port_saved_pairing) + pairing.port + ".");
            }
            @Override public void failure(String reason) {
                if (current == attempt) update(State.ERROR, reason);
            }
        });
    }

    private void failInput(String reason) {
        ++attempt;
        if (pending != null) bridge.cancelPairing();
        pending = null;
        update(State.ERROR, reason);
    }

    private void update(State next, String detail) {
        state = next;
        message = detail;
        refresh();
    }
}
