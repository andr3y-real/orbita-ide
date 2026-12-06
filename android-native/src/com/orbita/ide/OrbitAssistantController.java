package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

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

    void bridgeStatusChanged() { screens.bridgeStatusChanged(); }

    void bridgeRecovered() {
        pollNotifications(true);
        screens.bridgeRecovered();
    }

    void paused() { screens.saveCurrentDraft(); }
    void destroyed() {
        accounts.destroy();
        screens.images.close();
        screens.documents.close();
        screens.destroyBrowser();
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
            channel.setDescription(localized(R.string.orbita_ide_notifications_and_completed_tasks));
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
                activity.toast(localized(R.string.this_activity_does_not_have_a_screen));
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

    @Override public void openFile(JSONObject payload, OrbitAssistantView.Result callback) {
        bridge.openFile(payload, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) { if (!destroyed) callback.success(value); }
            @Override public void failure(String message) { if (!destroyed) callback.failure(message); }
        });
    }

    @Override public void importFiles(String workspace, String folder, java.util.List<android.net.Uri> files,
                                      OrbitAssistantView.Result callback) {
        bridge.importFiles(workspace, folder, files, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject result) {
                if (!destroyed) callback.success(result);
            }
            @Override public void failure(String message) {
                if (!destroyed) callback.failure(message);
            }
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
        activity.toast(localized(R.string.preparing_audio));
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
        activity.toast(localized(R.string.audio_interrupted));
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
                activity.toast(localized(R.string.android_was_unable_to_play_audio));
                return true;
            });
            player.prepareAsync();
        } catch (RuntimeException | IOException error) {
            releasePlayer();
            activity.toast(localized(R.string.android_was_unable_to_open_audio));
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
        java.util.Locale deviceLocale = activity.getResources().getConfiguration().getLocales().get(0);
        java.util.Locale speechLocale = "pt".equals(deviceLocale.getLanguage()) ? deviceLocale : java.util.Locale.US;
        Intent recognize = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                        speechLocale.toLanguageTag());
        try {
            dictation = listener;
            activity.startActivityForResult(recognize, OrbitActivityRequests.DICTATION);
        } catch (ActivityNotFoundException error) {
            dictation = null;
            activity.toast(localized(R.string.the_voice_recognition_service_is_unavailable));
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
        if (screens.images.handleResult(request, result, data)
                || screens.documents.handleResult(request, result, data)) return true;
        if (request == OrbitActivityRequests.DICTATION) {
            Consumer<String> listener = dictation;
            dictation = null;
            if (result == Activity.RESULT_OK && listener != null && data != null) {
                ArrayList<String> matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (matches != null && !matches.isEmpty()) listener.accept(matches.get(0));
            }
            return true;
        }
        if (request != OrbitActivityRequests.PAIR_DOCUMENT) return false;
        if (result == Activity.RESULT_OK && data != null && data.getData() != null) {
            try (InputStream input = activity.getContentResolver().openInputStream(data.getData())) {
                JSONObject pair = new JSONObject(OrbitAssistantBridge.read(input));
                int port = pair.optInt("port", OrbitAssistantBridge.DEFAULT_PORT);
                if (pair.has("url")) {
                    android.net.Uri uri = android.net.Uri.parse(pair.getString("url"));
                    if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1)
                        throw new JSONException(localized(R.string.address_outside_the_device));
                    port = uri.getPort();
                }
                pair(port, pair.getString("token"), null);
            } catch (IOException | JSONException | SecurityException error) {
                activity.toast(localized(R.string.the_connection_file_is_invalid_or_could));
            }
        }
        return true;
    }

    private FrameLayout settings() {
        OrbitAssistantViewVisual design = screens.ui;
        OrbitAssistantViewVisual.Backdrop frame = screens.backdrop();
        LinearLayout outer = screens.columnOver(frame);
        design.add(outer, screens.top(localized(R.string.settings), "", false,
                () -> navigate("assistant"), null, null), -1, 52);
        ScrollView scroller = design.scroll();
        LinearLayout body = design.column();
        design.padding(body, 14, 18);
        scroller.addView(body);
        design.flex(outer, scroller);

        LinearLayout preferences = design.boxed(14);
        design.add(body, preferences, -1, -2);
        settingsRow(preferences, "ai", R.string.accounts_and_models, () -> navigate("accounts"));
        settingsRow(preferences, "terminal", R.string.codex_accounts, accounts::showCodex);
        settingsRow(preferences, "browser", R.string.agent_browser_cookies, screens::openBrowserSettings);
        settingsRow(preferences, "clock", R.string.memory_orbita_memory, screens::openMemorySettings);
        design.gap(body, 14);

        LinearLayout connection = design.column();
        TextView status = design.text(bridge.configured() ? localized(R.string.connection_saved) : localized(R.string.waiting_for_connection_to_termux),
                13, OrbitAssistantViewVisual.MUTED);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        design.add(connection, status, -1, 34);
        EditText port = design.field(localized(R.string.ui_local_port), Integer.toString(bridge.port()), false);
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        EditText token = design.field(localized(R.string.bridge_token), "", false);
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        design.add(connection, port, -1, -2);
        design.gap(connection, 7);
        design.add(connection, token, -1, -2);
        settingsAction(connection, localized(R.string.connect), () -> {
            int number;
            try { number = Integer.parseInt(port.getText().toString().trim()); }
            catch (NumberFormatException error) { number = -1; }
            if (number < 1 || number > 65535) {
                port.setError(localized(R.string.use_a_port_from_1_to_65535));
                port.requestFocus();
                return;
            }
            String credential = token.getText().toString().trim();
            if (credential.isEmpty()) {
                token.setError(localized(R.string.enter_the_bridge_token));
                token.requestFocus();
                return;
            }
            pair(number, credential, status);
        });
        settingsAction(connection, localized(R.string.import_connection_file), () -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE);
            try { activity.startActivityForResult(picker, OrbitActivityRequests.PAIR_DOCUMENT); }
            catch (ActivityNotFoundException error) { activity.toast(localized(R.string.the_file_chooser_is_unavailable)); }
        });
        settingsAction(connection, localized(R.string.reopen_initial_configuration), activity::openOnboarding);
        settingsAction(connection, localized(R.string.check_connection), () -> {
            status.setText(localized(R.string.ui_checking));
            bridge.request("status", new JSONObject(), new OrbitAssistantBridge.Reply() {
                @Override public void success(JSONObject value) { status.setText(statusLabel(value)); }
                @Override public void failure(String message) { status.setText(message); }
            });
        });

        LinearLayout advanced = design.boxed(14);
        design.add(body, advanced, -1, -2);
        settingsRow(advanced, "terminal", R.string.connection_to_local_bridge,
                () -> new OrbitAssistantSheet.Builder(design)
                        .setTitle(localized(R.string.connection_to_local_bridge)).setView(connection).show());
        LinearLayout agentPermissions = design.column();
        settingsRow(advanced, "check", R.string.agent_approvals,
                () -> new OrbitAssistantSheet.Builder(design)
                        .setTitle(localized(R.string.agent_approvals)).setView(agentPermissions).show());
        android.widget.Switch automatic = settingsSwitch(localized(R.string.automatic_approval), false);
        automatic.setEnabled(false);
        design.add(agentPermissions, automatic, -1, -2);
        TextView modeStatus = design.text(localized(R.string.loading_preference), 12, OrbitAssistantViewVisual.MUTED);
        design.add(agentPermissions, modeStatus, -1, -2);
        String modeDescription = localized(R.string.automatically_approves_actions_allowed_in_chat_and)
                + localized(R.string.the_configuration_is_saved_in_the_bridge);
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

    private void settingsRow(LinearLayout group, String glyph, int label, Runnable action) {
        OrbitAssistantViewVisual design = screens.ui;
        if (group.getChildCount() > 0) design.add(group, design.line(), -1, 1);
        LinearLayout row = design.row();
        design.padding(row, 8, 0);
        design.add(row, design.icon(glyph, 17, OrbitAssistantViewVisual.MUTED), 32, 32);
        design.gap(row, 8);
        design.flex(row, design.title(localized(label), 14));
        design.add(row, design.icon("arrow_right", 13, OrbitAssistantViewVisual.MUTED), 24, 24);
        design.clickable(row, 0, 9, 0, action);
        design.tactile(row);
        design.add(group, row, -1, 52);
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
        if (status != null) status.setText(localized(R.string.ui_connecting));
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
        return localized(R.string.connected_bridge) + (model.isEmpty() ? "" : " · " + model);
    }
}
