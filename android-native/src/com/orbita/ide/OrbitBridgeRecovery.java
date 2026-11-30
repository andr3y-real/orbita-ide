package com.orbita.ide;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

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
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable probeTask = this::probe;
    private OrbitAssistantSheet dialog;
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
                    restartDeadline = 0;
                    manualRecovery = false;
                    failedProbes = 0;
                    prompted = false;
                    dismiss();
                    if (recovered) {
                        activity.toast("Ponte online. Você já pode continuar.");
                    }
                    if (recovered || wasOffline) onRecovered.run();
                    break;
                case OFFLINE:
                    if (restartDeadline != 0) {
                        if (SystemClock.elapsedRealtime() < restartDeadline) {
                            schedule(RETRY_INTERVAL);
                            return;
                        }
                        restartDeadline = 0;
                        fallback("A ponte ainda não respondeu. Você pode religá-la no Termux.");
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
                        restartDeadline = 0;
                        dismiss();
                        activity.toast("A ponte respondeu, mas a conexão salva precisa ser conferida.");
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
                .setTitle("A ponte caiu")
                .setMessage("Quer religar a ponte no Termux para continuar na Órbita?")
                .setNegativeButton("Agora não", null)
                .setPositiveButton("Sim, religar", (d, which) -> askPermissionOrRestart())
                .show();
    }

    private void askPermissionOrRestart() {
        if (activity.getPackageManager().getLaunchIntentForPackage(TERMUX) == null) {
            activity.toast("Termux não encontrado neste aparelho.");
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
            fallback("A permissão do Android ficou pendente. Você ainda pode religar a ponte pelo Termux.");
        }
    }

    private void restart() {
        Intent command = new Intent("com.termux.RUN_COMMAND")
                .setClassName(TERMUX, "com.termux.app.RunCommandService")
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra("com.termux.RUN_COMMAND_PATH", "$PREFIX/bin/bash")
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", new String[]{
                        "-c", "exec " + COMMAND})
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true);
        try {
            if (activity.startService(command) == null) {
                fallback("O Android não encontrou o serviço de comandos do Termux.");
                return;
            }
        } catch (SecurityException | IllegalStateException error) {
            fallback("O Android não liberou o comando automático no Termux.");
            return;
        }

        dismiss();
        restartDeadline = SystemClock.elapsedRealtime() + RESTART_WINDOW;
        dialog = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(true)
                .setTitle("Religando a ponte…")
                .setMessage("A Órbita vai continuar assim que a conexão for confirmada.")
                .setView(new OrbitAssistantViewVisual.OrbitDotsView(activity))
                .setNeutralButton("Abrir Termux", (d, which) -> openTermux(false))
                .setNegativeButton("Fechar", null)
                .show();
        checkSoon();
    }

    private void fallback(String reason) {
        dismiss();
        dialog = new OrbitAssistantSheet.Builder(ui)
                .setOnboardingStyle(true)
                .setTitle("Religar no Termux")
                .setMessage(reason + "\n\nAbra o Termux e cole o comando que a Órbita vai copiar. "
                        + "A opção Ativar automático também habilita a integração de comandos no Termux.")
                .setNegativeButton("Fechar", null)
                .setNeutralButton("Ativar automático", (d, which) -> openTermux(true))
                .setPositiveButton("Abrir Termux", (d, which) -> openTermux(false))
                .show();
    }

    private void openTermux(boolean enable) {
        Intent launch = activity.getPackageManager().getLaunchIntentForPackage(TERMUX);
        if (launch == null) {
            activity.toast("Termux não encontrado neste aparelho.");
            return;
        }
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("Religar ponte Órbita", COMMAND + (enable ? " --allow-app" : "")));
        try {
            activity.startActivity(launch);
            restartDeadline = 0;
            manualRecovery = true;
            activity.toast("Comando copiado. Cole no Termux e volte à Órbita.");
        } catch (SecurityException | android.content.ActivityNotFoundException error) {
            activity.toast("O Android não conseguiu abrir o Termux.");
        }
    }

    private void dismiss() {
        if (dialog == null) return;
        if (dialog.isShowing()) dialog.dismiss();
        dialog = null;
    }
}
