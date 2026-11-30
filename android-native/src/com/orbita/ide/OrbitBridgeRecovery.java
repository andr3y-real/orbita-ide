package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.UUID;
import java.util.function.BooleanSupplier;

final class OrbitBridgeRecovery {
    static final int TERMUX_PERMISSION_REQUEST = 833;
    private static final String TERMUX = OrbitOnboarding.TERMUX_PACKAGE;
    private static final String PERMISSION = "com.termux.permission.RUN_COMMAND";
    private static final String HELPER = ".local/share/orbita-ide/recover.sh";
    private static final String COMMAND = "bash \"$HOME/" + HELPER + "\"";
    private static final long POLL_INTERVAL = 8_000L;
    private static final long RETRY_INTERVAL = 1_250L;
    private static final long RESTART_WINDOW = 22_000L;

    private final MainActivity activity;
    private final OrbitAssistantBridge bridge;
    private final OrbitAssistantViewVisual ui;
    private final BooleanSupplier shouldMonitor;
    private final Runnable onRecovered;
    private final String resultAction = "com.orbita.ide.BRIDGE_RESTART_RESULT." + UUID.randomUUID();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable probeTask = this::probe;
    private final BroadcastReceiver commandResult = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (restartDeadline == 0 || intent.getIntExtra("attempt", 0) != restartAttempt) return;
            Bundle result = intent.getBundleExtra("result");
            if (result == null) return;
            String error = result.getString("errmsg", "");
            String reason = localized(R.string.the_recovery_command_ended_before_the_bridge);
            boolean needsActivation = error.contains("allow-external-apps");
            if (needsActivation) {
                reason = localized(R.string.termux_still_needs_to_authorize_commands_from)
                        + localized(R.string.tap_auto_enable_and_paste_the_command);
            } else if (result.getInt("err", -1) != -1 || result.getInt("exitCode", 0) != 0) {
                reason = localized(R.string.termux_was_unable_to_execute_the_recovery);
            }
            // A bridge started in parallel may already be online.
            restartFailure = reason;
            activationRequired = needsActivation;
            checkSoon();
        }
    };
    private OrbitAssistantSheet dialog;
    private PendingIntent restartResult;
    private int restartAttempt;
    private String restartFailure;
    private boolean activationRequired;
    private boolean resumed;
    private boolean probing;
    private boolean prompted;
    private boolean permissionGrantedOnResume;
    private boolean manualRecovery;
    private int failedProbes;
    private long restartDeadline;

    OrbitBridgeRecovery(MainActivity activity, BooleanSupplier shouldMonitor, Runnable onRecovered) {
        this.activity = activity;
        bridge = OrbitAssistantBridge.get(activity);
        ui = new OrbitAssistantViewVisual(activity);
        this.shouldMonitor = shouldMonitor;
        this.onRecovered = onRecovered;
        IntentFilter filter = new IntentFilter(resultAction);
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(commandResult, filter, Context.RECEIVER_NOT_EXPORTED);
        else activity.registerReceiver(commandResult, filter);
    }

    void resume() {
        resumed = true;
        if (permissionGrantedOnResume) {
            permissionGrantedOnResume = false;
            restart();
        } else {
            checkSoon();
        }
    }

    void pause() {
        resumed = false;
        handler.removeCallbacks(probeTask);
    }

    void destroy() {
        pause();
        clearRestart();
        activity.unregisterReceiver(commandResult);
        dismiss();
    }

    void checkSoon() { schedule(0); }

    private void schedule(long delay) {
        handler.removeCallbacks(probeTask);
        if (resumed && bridge.configured() && (shouldMonitor.getAsBoolean() || restartDeadline != 0))
            handler.postDelayed(probeTask, delay);
    }

    private void probe() {
        if (!resumed || probing || !bridge.configured()) return;
        if (!shouldMonitor.getAsBoolean() && restartDeadline == 0) return;
        probing = true;
        bridge.probe(result -> {
            probing = false;
            if (!resumed || activity.isFinishing() || !bridge.configured()) return;
            if (!shouldMonitor.getAsBoolean() && restartDeadline == 0) return;
            switch (result) {
                case ONLINE:
                    boolean recovered = restartDeadline != 0 || manualRecovery;
                    boolean wasOffline = failedProbes > 0;
                    clearRestart();
                    manualRecovery = false;
                    failedProbes = 0;
                    prompted = false;
                    dismiss();
                    if (recovered) {
                        activity.toast(localized(R.string.bridge_online_you_can_now_continue));
                    }
                    if (recovered || wasOffline) onRecovered.run();
                    break;
                case OFFLINE:
                    if (restartDeadline != 0) {
                        if (restartFailure != null) {
                            String reason = restartFailure;
                            boolean needsActivation = activationRequired;
                            clearRestart();
                            fallback(reason, needsActivation);
                            break;
                        }
                        if (SystemClock.elapsedRealtime() < restartDeadline) {
                            schedule(RETRY_INTERVAL);
                            return;
                        }
                        clearRestart();
                        fallback(localized(R.string.the_bridge_still_hasn_t_responded_you));
                    } else if (!prompted && ++failedProbes >= 2) {
                        prompted = true;
                        askToRestart();
                    } else if (!prompted) {
                        schedule(RETRY_INTERVAL);
                        return;
                    }
                    break;
                case INVALID:
                    failedProbes = 0;
                    if (restartDeadline != 0) {
                        clearRestart();
                        dismiss();
                        activity.toast(localized(R.string.the_bridge_responded_but_the_saved_connection));
                    }
                    break;
            }
            schedule(POLL_INTERVAL);
        });
    }

    private void askToRestart() {
        dismiss();
        dialog = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(true)
                .setTitle(localized(R.string.the_bridge_fell))
                .setMessage(localized(R.string.do_you_want_to_reconnect_the_bridge))
                .setNegativeButton(localized(R.string.not_now), null)
                .setPositiveButton(localized(R.string.restart_bridge), (d, which) -> askPermissionOrRestart())
                .show();
    }

    private void askPermissionOrRestart() {
        if (activity.getPackageManager().getLaunchIntentForPackage(TERMUX) == null) {
            activity.toast(localized(R.string.termux_not_found_on_this_device));
            return;
        }
        if (activity.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{PERMISSION}, TERMUX_PERMISSION_REQUEST);
            return;
        }
        restart();
    }

    void permissionResult(boolean granted) {
        if (granted) {
            if (resumed) restart();
            else permissionGrantedOnResume = true;
        } else {
            fallback(localized(R.string.android_permission_was_pending_you_can_still));
        }
    }

    private void restart() {
        clearRestart();
        int flags = PendingIntent.FLAG_ONE_SHOT;
        if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
        int attempt = ++restartAttempt;
        restartResult = PendingIntent.getBroadcast(activity, attempt,
                new Intent(resultAction).setPackage(activity.getPackageName()).putExtra("attempt", attempt), flags);
        Intent command = new Intent("com.termux.RUN_COMMAND")
                .setClassName(TERMUX, "com.termux.app.RunCommandService")
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/bin/bash")
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{
                        "-c", "exec " + COMMAND})
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", restartResult);
        restartDeadline = SystemClock.elapsedRealtime() + RESTART_WINDOW;
        try {
            if (activity.startService(command) == null) {
                clearRestart();
                fallback(localized(R.string.android_could_not_find_termux_command_service));
                return;
            }
        } catch (SecurityException | IllegalStateException error) {
            clearRestart();
            fallback(localized(R.string.android_did_not_release_the_automatic_command));
            return;
        }

        dismiss();
        dialog = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(true)
                .setTitle(localized(R.string.reconnecting_the_bridge))
                .setMessage(localized(R.string.orbita_will_continue_once_the_connection_is))
                .setView(new OrbitAssistantViewVisual.OrbitDotsView(activity))
                .setNeutralButton(localized(R.string.open_termux), (d, which) -> openTermux(false))
                .setNegativeButton(localized(R.string.close), null)
                .show();
        checkSoon();
    }

    private void fallback(String reason) {
        fallback(reason, false);
    }

    private void fallback(String reason, boolean needsActivation) {
        dismiss();
        OrbitAssistantSheet.Builder sheet = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(true)
                .setTitle(needsActivation ? localized(R.string.enable_recovery_on_termux) : localized(R.string.reconnect_to_termux))
                .setNegativeButton(localized(R.string.close), null);
        if (needsActivation) {
            sheet.setMessage(reason)
                    .setPositiveButton(localized(R.string.enable_automatic_recovery), (d, which) -> openTermux(true));
        } else {
            sheet.setMessage(reason + localized(R.string.n_nopen_termux_and_paste_the_command)
                            + localized(R.string.the_enable_automatic_option_also_enables_command))
                    .setNeutralButton(localized(R.string.enable_automatic_recovery), (d, which) -> openTermux(true))
                    .setPositiveButton(localized(R.string.open_termux), (d, which) -> openTermux(false));
        }
        dialog = sheet.show();
    }

    private void openTermux(boolean enable) {
        Intent launch = activity.getPackageManager().getLaunchIntentForPackage(TERMUX);
        if (launch == null) {
            activity.toast(localized(R.string.termux_not_found_on_this_device));
            return;
        }
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText(localized(R.string.restart_orbita_bridge), COMMAND + (enable ? " --allow-app" : "")));
        try {
            activity.startActivity(launch);
            clearRestart();
            manualRecovery = true;
            activity.toast(localized(R.string.command_copied_paste_in_termux_and_return));
        } catch (SecurityException | android.content.ActivityNotFoundException error) {
            activity.toast(localized(R.string.android_was_unable_to_open_termux));
        }
    }

    private void clearRestart() {
        restartDeadline = 0;
        restartFailure = null;
        activationRequired = false;
        if (restartResult != null) {
            restartResult.cancel();
            restartResult = null;
        }
    }

    private void dismiss() {
        if (dialog == null) return;
        if (dialog.isShowing()) dialog.dismiss();
        dialog = null;
    }
}
