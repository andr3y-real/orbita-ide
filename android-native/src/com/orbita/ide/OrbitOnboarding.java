package com.orbita.ide;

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
        void changed(State state, boolean termuxInstalled, String message, boolean enterIde);
    }

    private static final class Pairing {
        final int port;
        final String token;

        Pairing(String port, String token) {
            if (port == null || !port.matches("[0-9]{1,5}"))
                throw new IllegalArgumentException("Informe uma porta local de 1 a 65535.");
            this.port = Integer.parseInt(port);
            if (this.port < 1 || this.port > 65535)
                throw new IllegalArgumentException("Informe uma porta local de 1 a 65535.");
            if (!OrbitAssistantBridge.validToken(token))
                throw new IllegalArgumentException("O token de pareamento está ausente ou tem formato inválido.");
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
        listener.changed(state, termuxInstalled(), message, false);
    }

    void checkSaved(boolean startup, boolean manual) {
        int current = ++attempt;
        update(manual ? State.VALIDATING_HANDSHAKE : State.CHECKING, "Verificando conexão salva…");
        if (!bridge.configured()) {
            update(manual ? State.ERROR : State.NEEDS_SETUP, termuxInstalled()
                    ? "Nenhum pareamento salvo." : "Termux não instalado. Instale o Termux para configurar a ponte.");
            return;
        }
        bridge.checkPairing(new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (current != attempt) return;
                state = State.PAIRED;
                message = "Ponte autenticada e pronta na porta " + bridge.port() + ".";
                listener.changed(state, termuxInstalled(), message,
                        startup && completedBefore());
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
                throw new IllegalArgumentException("Link orbita://pair inválido.");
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
                        throw new IllegalArgumentException("O JSON deve apontar para 127.0.0.1.");
                    port = Integer.toString(url.getPort());
                }
                validate(new Pairing(port, json.optString("token", null)));
            } catch (JSONException error) {
                failInput("JSON de pareamento inválido.");
            } catch (IllegalArgumentException error) {
                failInput(error.getMessage());
            }
        } else if (!input.isEmpty()) {
            receive(Uri.parse(input));
        } else if (pending != null) {
            validate(pending);
        } else {
            checkSaved(false, true);
        }
    }

    void waiting() {
        update(State.WAITING_PAIR, "Execute o comando no Termux e aguarde o link de pareamento.");
    }

    void termuxUnavailable() {
        update(State.ERROR, termuxInstalled()
                ? "O Android não conseguiu abrir o Termux." : "Termux não instalado.");
    }

    boolean complete() {
        if (state != State.PAIRED) return false;
        bridge.preferences().edit().putBoolean(COMPLETE, true).apply();
        return true;
    }

    boolean completedBefore() { return bridge.preferences().getBoolean(COMPLETE, false); }

    void fileError() { failInput("Não foi possível ler o arquivo JSON de pareamento."); }

    void reset() {
        ++attempt;
        pending = null;
        bridge.preferences().edit().remove(COMPLETE).apply();
        if (bridge.resetPairing()) update(State.NEEDS_SETUP, "Pareamento limpo neste app.");
        else update(State.ERROR, "O Android não conseguiu gravar a limpeza do pareamento.");
    }

    private void validate(Pairing pairing) {
        int current = ++attempt;
        pending = pairing;
        update(State.VALIDATING_HANDSHAKE, "Autenticando a ponte na porta " + pairing.port + "…");
        bridge.pair(pairing.port, pairing.token, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (current != attempt) return;
                pending = null;
                update(State.PAIRED, "Ponte autenticada e pareamento salvo na porta " + pairing.port + ".");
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
