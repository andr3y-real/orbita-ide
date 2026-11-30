package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** Shared browser authorization for Settings and onboarding. */
final class OrbitGoogleLogin {
    private final Activity activity;
    private final OrbitModelPicker.Requester requester;
    private final IntSupplier port;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int generation;
    private boolean running;

    OrbitGoogleLogin(Activity activity, OrbitModelPicker.Requester requester, IntSupplier port) {
        this.activity = activity;
        this.requester = requester;
        this.port = port;
    }

    boolean running() { return running; }

    void cancel() {
        ++generation;
        running = false;
        handler.removeCallbacksAndMessages(null);
    }

    void start(Consumer<String> status, Consumer<String> connected, Consumer<String> failed) {
        if (running) return;
        running = true;
        int current = ++generation;
        status.accept(localized(R.string.opening_authorization_in_the_browser));
        Consumer<String> error = message -> {
            if (current != generation) return;
            running = false;
            failed.accept(message);
        };
        requester.request("google.login.start", OrbitAssistantBridge.object(), result -> {
            if (current != generation) return;
            Uri url = Uri.parse(result.optString("url"));
            String attempt = result.optString("attempt");
            if (!"http".equals(url.getScheme()) || !"127.0.0.1".equals(url.getHost())
                    || url.getPort() != port.getAsInt() || !"/v1/orbita/google/browser".equals(url.getPath())
                    || attempt.isEmpty() || !attempt.equals(url.getQueryParameter("state"))) {
                error.accept(localized(R.string.the_login_address_you_received_is_invalid));
                return;
            }
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, url).addCategory(Intent.CATEGORY_BROWSABLE));
            } catch (ActivityNotFoundException | SecurityException ex) {
                error.accept(localized(R.string.no_browser_available_to_open_authorization));
                return;
            }
            status.accept(localized(R.string.authorize_in_the_browser_and_return_to_2));
            long deadline = SystemClock.elapsedRealtime() + 1000L * result.optInt("expires_in", 600);
            poll(current, attempt, deadline, status, connected, error);
        }, error);
    }

    private void poll(int current, String attempt, long deadline, Consumer<String> status,
                      Consumer<String> connected, Consumer<String> failed) {
        handler.postDelayed(() -> {
            if (current != generation) return;
            if (SystemClock.elapsedRealtime() >= deadline) {
                failed.accept("O login expirou. Inicie outra tentativa.");
                return;
            }
            requester.request("google.login.poll", OrbitAssistantBridge.object("attempt", attempt), result -> {
                if (current != generation) return;
                switch (result.optString("status")) {
                    case "connected":
                        running = false;
                        connected.accept(result.optString("account_id"));
                        break;
                    case "failed":
                        failed.accept(result.optString("error", "O login falhou."));
                        break;
                    default:
                        poll(current, attempt, deadline, status, connected, failed);
                        break;
                }
            }, message -> {
                if (current != generation) return;
                status.accept(message);
                poll(current, attempt, deadline, status, connected, failed);
            });
        }, 1700);
    }
}
