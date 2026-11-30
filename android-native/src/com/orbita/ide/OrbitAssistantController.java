package com.orbita.ide;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.function.Consumer;

/** Coordinates navigation, bridge lifecycle, notifications, and audio playback for Órbita IDE. */
final class OrbitAssistantController implements OrbitAssistantView.Host {
    private static final int DICTATION = 830;
    private static final int PAIR_DOCUMENT = 831;
    private final MainActivity activity;
    private final OrbitAssistantBridge bridge;
    private final OrbitAssistantView screens;
    private final OrbitAssistantAccounts accounts;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Consumer<String> dictation;
    private MediaPlayer player;
    private File playing;
    private int playRequest;
    private boolean destroyed;
    private long lastNotificationPoll;

    OrbitAssistantController(MainActivity activity) {
        this.activity = activity;
        bridge = OrbitAssistantBridge.get(activity);
        screens = new OrbitAssistantView(activity, this);
        accounts = new OrbitAssistantAccounts(activity, screens, this, bridge);
    }

    void resumed() {
        pollNotifications(true);
        screens.resumed();
    }

    void bridgeRecovered() {
        pollNotifications(true);
        screens.bridgeRecovered();
    }

    void paused() { }
    void destroyed() {
        accounts.destroy();
        screens.images.close();
        destroyed = true;
        playRequest++;
        ui.removeCallbacksAndMessages(null);
        releasePlayer();
    }

    private void pollNotifications(boolean force) {
        if (destroyed || !bridge.configured()) return;
        long nowMs = System.currentTimeMillis();
        if (!force && nowMs - lastNotificationPoll < 8000) return;
        lastNotificationPoll = nowMs;
        bridge.request("notifications.poll", new JSONObject(), new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (destroyed) return;
                org.json.JSONArray items = value.optJSONArray("items");
                if (items == null || items.length() == 0) return;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.optJSONObject(i);
                    if (item == null) continue;
                    showProactiveNotification(
                            item.optString("id", String.valueOf(i)),
                            item.optString("title", "Órbita IDE"),
                            item.optString("message", "")
                    );
                }
            }
            @Override public void failure(String message) {}
        });
    }

    private void showProactiveNotification(String id, String title, String message) {
        if (message == null || message.trim().isEmpty()) return;
        android.app.NotificationManager nm = activity.getSystemService(android.app.NotificationManager.class);
        if (nm == null) return;
        String channelId = "orbita_ide_proactive";
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationChannel channel = new android.app.NotificationChannel(
                    channelId, "Órbita IDE · Avisos", android.app.NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("Notificações e conclusões da Órbita IDE");
            nm.createNotificationChannel(channel);
        }
        Intent open = new Intent(activity, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                activity, id.hashCode(), open,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        android.app.Notification.Builder builder = android.os.Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(activity, channelId)
                : new android.app.Notification.Builder(activity);
        builder.setSmallIcon(R.drawable.ic_launcher)
                .setColor(0xff121417)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(message))
                .setAutoCancel(true)
                .setContentIntent(pi);
        nm.notify(id.hashCode(), builder.build());
    }


    boolean back(String scene) {
        if ("assistant".equals(scene)) {
            activity.hideKeyboard();
            return screens.back();
        }
        if ("assistant.accounts".equals(scene)) {
            navigate("assistant.settings");
            return true;
        }
        if (scene.startsWith("assistant.")) {
            activity.hideKeyboard();
            if (!"assistant.settings".equals(scene) && screens.back()) return true;
            navigate("assistant");
            return true;
        }
        return false;
    }

    @Override public void navigate(String route) {
        if (destroyed) return;
        String scene = "assistant." + route;
        View content;
        switch (route) {
            case "home":
                activity.goHome();
                return;
            case "assistant":
                scene = "assistant";
                content = screens.chat("resume");
                break;
            case "chat":
            case "dev":
            case "voice":
            case "resume":
                scene = "assistant";
                content = screens.chat(route);
                break;
            case "projects": content = screens.projects(); break;
            case "workspace": content = screens.workspace(); break;
            case "files": content = screens.files(); break;
            case "assistant.settings":
                activity.showPanel("assistant.settings", settings());
                return;
            case "accounts": content = accounts.open(); break;
            default:
                activity.toast("Esta atividade não tem uma tela para abrir.");
                return;
        }
        FrameLayout panel = new FrameLayout(activity);
        panel.setClickable(true);
        if (content.getParent() instanceof android.view.ViewGroup)
            ((android.view.ViewGroup) content.getParent()).removeView(content);
        panel.addView(content, new FrameLayout.LayoutParams(-1, -1));
        activity.showPanel(scene, panel);
    }

    @Override public void chooseModel(Consumer<String> changed) { accounts.quickModels(changed); }

    @Override public void chooseModel(String scope, java.util.function.BiConsumer<String, String> changed) {
        OrbitModelPicker.show(
                screens.ui,
                (action, payload, ok, fail) -> bridge.request(action, payload, new OrbitAssistantBridge.Reply() {
                    @Override public void success(JSONObject value) { if (!destroyed) ok.accept(value); }
                    @Override public void failure(String message) { if (!destroyed) fail.accept(message); }
                }),
                scope,
                () -> navigate("accounts"),
                changed,
                activity::toast
        );
    }

    @Override public void request(String action, JSONObject payload, OrbitAssistantView.Result callback) {
        bridge.request(action, payload, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) { if (!destroyed) callback.success(value); }
            @Override public void failure(String message) { if (!destroyed) callback.failure(message); }
        });
    }

    @Override public void stream(String action, JSONObject payload, OrbitAssistantView.Stream callback) {
        bridge.chat(action, payload, new OrbitAssistantBridge.ChatReply() {
            @Override public void started(JSONObject value) { if (!destroyed) callback.started(value); }
            @Override public void progress(JSONObject value) { if (!destroyed) callback.progress(value); }
            @Override public void delta(String text) { if (!destroyed) callback.delta(text); }
            @Override public void success(JSONObject value) { if (!destroyed) callback.success(value); }
            @Override public void failure(String message) { if (!destroyed) callback.failure(message); }
        });
    }

    @Override public void play(String text) {
        if (destroyed || text == null || text.trim().isEmpty()) return;
        final int request = ++playRequest;
        releasePlayer();
        activity.toast("Preparando áudio…");
        bridge.audio(text, new OrbitAssistantBridge.AudioReply() {
            @Override public void success(File audio) {
                if (destroyed || playRequest != request) {
                    audio.delete();
                    return;
                }
                playAudio(audio);
            }
            @Override public void failure(String message) {
                if (!destroyed && playRequest == request) activity.toast(message);
            }
        });
    }

    @Override public boolean voicePlaying() { return player != null; }

    @Override public void stopVoice() {
        playRequest++;
        releasePlayer();
        activity.toast("Áudio interrompido.");
    }

    private void playAudio(File audio) {
        playing = audio;
        player = new MediaPlayer();
        try {
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            player.setDataSource(audio.getAbsolutePath());
            player.setOnPreparedListener(MediaPlayer::start);
            player.setOnCompletionListener(ignored -> releasePlayer());
            player.setOnErrorListener((ignored, what, extra) -> {
                releasePlayer();
                activity.toast("O Android não conseguiu reproduzir o áudio.");
                return true;
            });
            player.prepareAsync();
        } catch (RuntimeException | IOException error) {
            releasePlayer();
            activity.toast("O Android não conseguiu abrir o áudio.");
        }
    }

    private void releasePlayer() {
        if (player != null) {
            MediaPlayer old = player;
            player = null;
            old.release();
        }
        if (playing != null) {
            playing.delete();
            playing = null;
        }
    }

    @Override public void dictate(Consumer<String> listener) {
        Intent recognize = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR");
        try {
            dictation = listener;
            activity.startActivityForResult(recognize, DICTATION);
        } catch (ActivityNotFoundException error) {
            dictation = null;
            activity.toast("O serviço de reconhecimento de voz está indisponível.");
        }
    }

    @Override public boolean openActivity(JSONObject event) {
        String route = event.optString("route", "");
        if (route.matches("chat|projects|workspace|files")) {
            navigate(route);
            return true;
        }
        return false;
    }

    boolean onActivityResult(int request, int result, Intent data) {
        if (screens.images.handleResult(request, result, data)) return true;
        if (request == DICTATION) {
            Consumer<String> listener = dictation;
            dictation = null;
            if (result == Activity.RESULT_OK && listener != null && data != null) {
                ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (matches != null && !matches.isEmpty()) listener.accept(matches.get(0));
            }
            return true;
        }
        if (request != PAIR_DOCUMENT) return false;
        if (result == Activity.RESULT_OK && data != null && data.getData() != null) {
            try (InputStream input = activity.getContentResolver().openInputStream(data.getData())) {
                JSONObject pair = new JSONObject(OrbitAssistantBridge.read(input));
                int port = pair.optInt("port", OrbitAssistantBridge.DEFAULT_PORT);
                if (pair.has("url")) {
                    android.net.Uri uri = android.net.Uri.parse(pair.getString("url"));
                    if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1)
                        throw new JSONException("Endereço fora do dispositivo");
                    port = uri.getPort();
                }
                pair(port, pair.getString("token"), null);
            } catch (IOException | JSONException | SecurityException error) {
                activity.toast("O arquivo de conexão é inválido ou não pôde ser aberto.");
            }
        }
        return true;
    }

    private FrameLayout settings() {
        OrbitAssistantViewVisual design = screens.ui;
        OrbitAssistantViewVisual.Backdrop frame = screens.backdrop();
        LinearLayout outer = screens.columnOver(frame);
        design.add(outer, screens.top("Configurações da Órbita IDE", "", true,
                () -> navigate("assistant"), null, null), -1, 52);
        ScrollView scroller = design.scroll();
        LinearLayout body = design.column();
        design.padding(body, 14, 18);
        scroller.addView(body);
        design.flex(outer, scroller);

        LinearLayout connection = settingsCard("Conexão com a ponte local");
        design.add(body, connection, -1, -2);
        TextView status = design.text(bridge.configured() ? "Conexão salva" : "Aguardando conexão com o Termux",
                13, OrbitAssistantViewVisual.MUTED);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        design.add(connection, status, -1, 34);
        EditText port = design.field("Porta local", Integer.toString(bridge.port()), false);
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText token = design.field("Token da ponte", "", false);
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        design.add(connection, port, -1, -2);
        design.gap(connection, 7);
        design.add(connection, token, -1, -2);
        settingsAction(connection, "Conectar", () -> {
            int number;
            try { number = Integer.parseInt(port.getText().toString().trim()); }
            catch (NumberFormatException error) { number = -1; }
            if (number < 1 || number > 65535) {
                port.setError("Use uma porta de 1 a 65535.");
                port.requestFocus();
                return;
            }
            String credential = token.getText().toString().trim();
            if (credential.isEmpty()) {
                token.setError("Informe o token da ponte.");
                token.requestFocus();
                return;
            }
            pair(number, credential, status);
        });
        settingsAction(connection, "Importar arquivo de conexão", () -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE);
            try { activity.startActivityForResult(picker, PAIR_DOCUMENT); }
            catch (ActivityNotFoundException error) { activity.toast("O seletor de arquivos está indisponível."); }
        });
        settingsAction(connection, "Reabrir configuração inicial", activity::openOnboarding);
        settingsAction(connection, "Contas e modelos", () -> navigate("accounts"));
        settingsAction(connection, "Memória (Órbita Memory)", screens::openMemorySettings);
        settingsAction(connection, "Verificar conexão", () -> {
            status.setText("Verificando…");
            bridge.request("status", new JSONObject(), new OrbitAssistantBridge.Reply() {
                @Override public void success(JSONObject value) { status.setText(statusLabel(value)); }
                @Override public void failure(String message) { status.setText(message); }
            });
        });

        design.gap(body, 12);
        LinearLayout agentPermissions = settingsCard("Aprovações do agente");
        design.add(body, agentPermissions, -1, -2);
        android.widget.Switch automatic = settingsSwitch("Aprovação automática", false);
        automatic.setEnabled(false);
        design.add(agentPermissions, automatic, -1, -2);
        TextView modeStatus = design.text("Carregando preferência…", 12, OrbitAssistantViewVisual.MUTED);
        design.add(agentPermissions, modeStatus, -1, -2);
        String modeDescription = "Aprova automaticamente as ações permitidas no chat e nos subagentes. "
                + "A configuração fica salva na ponte.";
        screens.request("chat.settings", new JSONObject(), result -> {
            automatic.setChecked(result.optBoolean("auto_approve"));
            automatic.setEnabled(true);
            modeStatus.setText(modeDescription);
        }, modeStatus::setText);
        automatic.setOnClickListener(view -> {
            boolean enabled = automatic.isChecked();
            automatic.setEnabled(false);
            screens.request("chat.settings", OrbitAssistantView.json("auto_approve", enabled), result -> {
                automatic.setChecked(result.optBoolean("auto_approve"));
                automatic.setEnabled(true);
                modeStatus.setText(modeDescription);
            }, error -> {
                automatic.setChecked(!enabled);
                automatic.setEnabled(true);
                modeStatus.setText(error);
            });
        });
        frame.setFocusableInTouchMode(true);
        frame.requestFocus();
        design.reveal(body, 12, 0);
        return frame;
    }

    private LinearLayout settingsCard(String title) {
        LinearLayout box = screens.ui.boxed(15);
        screens.ui.add(box, screens.ui.title(title, 18), -1, 37);
        return box;
    }

    private void settingsAction(LinearLayout card, String title, Runnable action) {
        screens.ui.gap(card, 7);
        screens.ui.add(card, screens.ui.button(title, action), -1, -2);
    }

    private android.widget.Switch settingsSwitch(String title, boolean checked) {
        android.widget.Switch control = new android.widget.Switch(activity);
        control.setText(title);
        control.setTextColor(OrbitAssistantViewVisual.TEXT);
        int[][] states = {{android.R.attr.state_checked}, {}};
        control.setThumbTintList(new android.content.res.ColorStateList(states, new int[]{
                OrbitAssistantViewVisual.TEXT, OrbitAssistantViewVisual.FAINT}));
        control.setTrackTintList(new android.content.res.ColorStateList(states, new int[]{
                OrbitAssistantViewVisual.MUTED, OrbitAssistantViewVisual.ITEM}));
        control.setChecked(checked);
        control.setMinHeight(screens.ui.dp(52));
        return control;
    }

    private void pair(int port, String token, TextView status) {
        if (status != null) status.setText("Conectando…");
        bridge.pair(port, token, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (status != null) status.setText(statusLabel(value));
                else activity.toast(statusLabel(value));
            }
            @Override public void failure(String message) {
                if (status != null) status.setText(message);
                else activity.toast(message);
            }
        });
    }

    private static String statusLabel(JSONObject value) {
        String model = value.optString("model");
        return "Ponte conectada" + (model.isEmpty() ? "" : " · " + model);
    }
}
