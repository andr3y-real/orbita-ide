package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.QuoteSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.text.style.URLSpan;
import android.text.TextUtils;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

public final class OrbitAssistantView {
    public interface Result {
        void success(JSONObject result);
        void failure(String error);
    }

    public interface Stream extends Result {
        default void started(JSONObject result) { }
        default void progress(JSONObject result) { }
        void delta(String text);
    }

    public interface Host {
        void navigate(String route);
        void request(String action, JSONObject payload, Result callback);
        void openFile(JSONObject payload, Result callback);
        void stream(String action, JSONObject payload, Stream callback);
        void importFiles(String workspace, String folder, java.util.List<android.net.Uri> files, Result callback);
        void play(String text);
        default void chooseModel(Consumer<String> changed) { navigate("accounts"); }
        default void chooseModel(String scope, java.util.function.BiConsumer<String, String> changed) {
            chooseModel(label -> changed.accept(label, label));
        }
        default void stopVoice() { }
        default boolean voicePlaying() { return false; }
        default void dictate(Consumer<String> listener) { listener.accept(null); }
        default boolean openActivity(JSONObject activity) { return false; }
    }

    final Activity activity;
    final Host host;
    final OrbitAssistantViewVisual ui;
    final OrbitAssistantViewWork work;
    final OrbitAssistantImages images;
    final OrbitAssistantDocuments documents;
    final OrbitAssistantMemory memory;
    private OrbitAgentBrowser agentBrowser;
    private String browserRequest = "";
    private JSONObject browserReport;
    private boolean browserSubmitting;
    private final java.util.Map<String, ArrayList<JSONObject>> fileDrafts = new java.util.HashMap<>();
    private final java.util.Map<String, ArrayList<OrbitAssistantImages.Item>> attachmentDrafts = new java.util.HashMap<>();
    final SharedPreferences prefs;

    private LinearLayout homeCard;
    private ImageView homeAvatar;
    private TextView homeStatusText;
    private TextView homeActionBtn;
    private LinearLayout homeStatusBox;
    private TextView homeStepTitle;
    private TextView homeStepSubtitle;
    private boolean homeRenderedActive;
    private long runStartedAt;
    private final Runnable homeTicker = new Runnable() {
        @Override public void run() {
            if (activity.isDestroyed() || !sending || homeCard == null) return;
            updateHomeDynamic();
            homeCard.postDelayed(this, 1000);
        }
    };
    private final java.util.Map<String, JSONObject> savedScopes = new java.util.HashMap<>();
    private String focusWorkspace = "";
    private String projectWorkspace = "";
    private String projectPath = "";
    private boolean devMode;
    private boolean checkedPersonalHistory;
    private JSONObject overview;
    private String overviewError = "";
    private boolean gettingOverview;
    private long lastOverview;
    private final ArrayList<Message> messages = new ArrayList<>();
    private ChatScreen currentChat;
    private String activeSession = "";
    private boolean openTeamOnReply;
    private String chatProject = "";
    private String focusPath = "";
    private boolean focusChanging;
    private String pendingChatId = "";
    private String nextDraft = "";
    private String chatDraft = "";
    private final java.util.Map<String, Integer> chatScroll = new java.util.HashMap<>();
    private final java.util.Set<String> expandedActivity = new java.util.HashSet<>();
    private final java.util.Set<String> expandedSources = new java.util.HashSet<>();
    private final java.util.LinkedHashMap<String, ArrayList<Message>> cachedMessages = new java.util.LinkedHashMap<>();
    private String currentDraftKey = "chat";
    private String modePreference() { return devMode ? "chat:dev" : "chat:personal"; }
    private final OrbitDraftStore draftStore;
    private final android.os.Handler draftHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable persistDraft = this::saveCurrentDraft;
    private final java.util.LinkedHashMap<String, String> drafts = new java.util.LinkedHashMap<>();
    private Runnable retryChat;
    private boolean chatDisconnected;
    private String requestedPause = "";
    private String chatError = "";
    private JSONObject chatProgress;
    private JSONObject sessionUsage;
    private JSONObject lastTerminal;
    private JSONArray subagents = new JSONArray();
    private String subagentJobId = "";
    private boolean openingTeamSheet;
    private Message pendingResponse;
    private Message executionAnchor;
    private final ArrayList<JSONObject> executionEvents = new ArrayList<>();
    private final java.util.LinkedHashMap<String, OrbitMonitorLog> monitorLogs = new java.util.LinkedHashMap<>();
    private JSONArray currentTodos = new JSONArray();
    private long executionSequence;
    private boolean executionExpanded;
    private long chatGeneration;
    private boolean sending;
    private boolean cancelRequested;
    private boolean chatCancelled;
    private boolean loadingChat;
    private String lastSearch = "";
    private String clearedDraft = "";
    private final Runnable reconnect = () -> overview(true);

    public OrbitAssistantView(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
        ui = new OrbitAssistantViewVisual(activity);
        prefs = activity.getSharedPreferences("orbita-assistant-ui", Activity.MODE_PRIVATE);
        draftStore = new OrbitDraftStore(activity);
        work = new OrbitAssistantViewWork(this);
        images = new OrbitAssistantImages(this);
        documents = new OrbitAssistantDocuments(this);
        memory = new OrbitAssistantMemory(this);
        activeSession = prefs.getString("chat:personal", "");
        currentDraftKey = activeSession.isEmpty() ? "chat" : activeSession;
        chatDraft = draftStore.read(currentDraftKey);
    }

    void saveCurrentDraft() {
        draftHandler.removeCallbacks(persistDraft);
        draftStore.save(currentDraftKey, chatDraft);
    }

    void destroyBrowser() {
        if (agentBrowser != null) agentBrowser.dispose();
    }

    private OrbitAgentBrowser browser() {
        if (agentBrowser == null) agentBrowser = new OrbitAgentBrowser(activity, ui);
        return agentBrowser;
    }

    public View homeCard() {
        if (homeCard == null) {
            homeCard = ui.boxed(10);
            homeCard.setBackground(ui.background(CHAT_SURFACE, 21, CHAT_LINE));
            drawHome();
            overview(false);
        } else if (homeCard.getParent() instanceof ViewGroup) {
            ((ViewGroup) homeCard.getParent()).removeView(homeCard);
        }
        return homeCard;
    }

    public void refreshHome() {
        drawHome();
        overview(true);
    }

    void resumed() {
        if (currentChat != null && currentChat.shell.isAttachedToWindow() && !sending && !activeSession.isEmpty()) {
            readHistory(true);
        }
    }

    void bridgeRecovered() {
        overview(true);
        if (currentChat == null || !currentChat.shell.isAttachedToWindow()) return;
        if (chatDisconnected && retryChat != null) retryChat.run();
        else readHistory(false);
    }

    public boolean back() { return (agentBrowser != null && agentBrowser.minimize()) || work.back(); }

    public View projects() { return work.projects(); }
    public View workspace() { return work.workspace(); }
    public View files() { return work.files(); }

    public View chat(String entry) {
        work.suspend();
        boolean voice = entry.equals("voice");
        if (currentChat == null) currentChat = new ChatScreen(chatDraft);
        if (!entry.equals("resume")) currentChat.setMode(entry.equals("dev"), false);
        if (!nextDraft.isEmpty()) {
            currentChat.draft.setText(nextDraft);
            currentChat.draft.setSelection(currentChat.draft.length());
            nextDraft = "";
        }
        if (!activeSession.isEmpty() && !sending) readHistory(true);
        if (overview == null) overview(false);
        ChatScreen screen = currentChat;
        if (voice) screen.shell.post(screen::dictation);
        if (!devMode && activeSession.isEmpty() && !sending && !checkedPersonalHistory) {
            checkedPersonalHistory = true;
            resumeLatestSession(false);
        }
        return screen.shell;
    }

    void openTerminal(JSONObject process) {
        if (currentChat == null || !currentChat.shell.isAttachedToWindow()) host.navigate("resume");
        if (currentChat == null) return;
        if (!devMode) currentChat.setMode(true, true);
        currentChat.dev.showProcess(process);
        currentChat.setTab(2, true);
    }

    void chatForProject(JSONObject project) {
        if (currentChat != null) currentChat.setMode(true, false);
        else devMode = true;
        String id = project.optString("id");
        switchChat(id, prefs.getString("chat:" + id, ""));
        projectWorkspace = project.optString("root");
        projectPath = project.optString("path");
        if (currentChat != null) currentChat.updateFolder();
        host.navigate("dev");
    }

    void prepareChat(String draft) {
        nextDraft = draft;
        host.navigate("chat");
    }

    OrbitAssistantViewVisual.Backdrop backdrop() {
        return ui.new Backdrop();
    }

    LinearLayout columnOver(FrameLayout shell) {
        LinearLayout frame = ui.column();
        shell.addView(frame, new FrameLayout.LayoutParams(MATCH, MATCH));
        return frame;
    }

    LinearLayout top(String title, String caption, boolean spark, Runnable back, Runnable search, Runnable settings) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(7), ui.dp(1), ui.dp(7), 0);
        ui.add(row, ui.iconButton("back", localized(R.string.back), 16, back), 40, 43);
        if (spark) {
            ui.add(row, ui.icon("ai", 16, ACCENT), 25, 36);
            ui.gap(row, 4);
        }
        LinearLayout heading = ui.column();
        ui.add(heading, ui.title(title, 15), MATCH, WRAP);
        if (!caption.isEmpty()) {
            ui.gap(heading, 4);
            ui.add(heading, ui.text(caption, 10, MUTED), MATCH, WRAP);
        }
        ui.flex(row, heading);
        if (search != null) ui.add(row, ui.iconButton("search", localized(R.string.ui_search), 17, search), 39, 43);
        if (settings != null) ui.add(row, ui.iconButton("dots", localized(R.string.more_options), 18, settings), 35, 43);
        return row;
    }

    void request(String action, JSONObject payload, Consumer<JSONObject> success, Consumer<String> failure) {
        host.request(action, payload, new Result() {
            @Override public void success(JSONObject result) {
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        success.accept(result);
                    }
                });
            }

            @Override public void failure(String error) {
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) failure.accept(error);
                });
            }
        });
    }

    void request(String action, JSONObject payload, Consumer<JSONObject> success) {
        request(action, payload, success, this::toast);
    }

    void toast(String text) {
        if (text != null && !text.trim().isEmpty()) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    private void overview(boolean force) {
        if (gettingOverview || (!force && System.currentTimeMillis() - lastOverview < 7000)) return;
        gettingOverview = true;
        request("overview", json(), result -> {
            gettingOverview = false;
            overviewError = "";
            overview = result;
            lastOverview = System.currentTimeMillis();
            drawHome();
            if (currentChat != null) currentChat.updateStatus();
        }, error -> {
            gettingOverview = false;
            overviewError = error == null ? localized(R.string.the_server_is_unavailable) : error;
            lastOverview = System.currentTimeMillis();
            drawHome();
            if (currentChat != null) currentChat.updateStatus();
        });
    }

    void openBrowserSettings() { browser().showCookieSettings(); }

    void bridgeStatusChanged() { if (currentChat != null) currentChat.updateStatus(); }

    String status() {
        if (activity instanceof MainActivity && ((MainActivity) activity).bridgeReconnecting())
            return localized(R.string.reconnecting_the_bridge);
        if (chatDisconnected) return localized(R.string.unavailable);
        if (!overviewError.isEmpty()) return localized(R.string.unavailable);
        if (overview == null) return localized(R.string.ui_connecting_2);
        return overview.optBoolean("online") ? "Online" : localized(R.string.unavailable);
    }

    int statusColor() { return MUTED; }

    private void drawHome() {
        if (homeCard == null) return;
        boolean active = sending;
        if (homeCard.getChildCount() > 0 && homeRenderedActive == active && homeStatusText != null) {
            updateHomeDynamic();
            return;
        }
        if (homeCard.getChildCount() > 0) ui.expand(homeCard);
        homeRenderedActive = active;
        homeCard.removeCallbacks(homeTicker);
        homeCard.removeAllViews();
        ui.padding(homeCard, 14, 12);

        LinearLayout header = ui.row();
        homeAvatar = ui.icon("ai", 14, 0xffffffff);
        homeAvatar.setBackground(ui.background(CHAT_SELECTED, 50, CHAT_LINE));
        ui.add(header, homeAvatar, 28, 28);
        ui.gap(header, 8);
        ui.add(header, ui.title("Órbita IDE", 14), WRAP, WRAP);
        ui.gap(header, 6);
        homeStatusText = ui.text("", 11, 0xff8e949a);
        ui.single(homeStatusText);
        ui.flex(header, homeStatusText);
        if (active) {
            homeActionBtn = ui.title(localized(R.string.stop), 11);
            homeActionBtn.setGravity(Gravity.CENTER);
            homeActionBtn.setTextColor(0xffd0d4d8);
            ui.padding(homeActionBtn, 12, 0);
            ui.clickable(homeActionBtn, 0xff25282c, 20, 0xff3a3e44, this::cancelFromHome);
            ui.tactile(homeActionBtn);
            ui.add(header, homeActionBtn, WRAP, 26);
        } else {
            homeActionBtn = null;
            ui.add(header, ui.iconButton("dots_h", localized(R.string.orbita_options), 17,
                    () -> ui.choose("Órbita IDE", new String[]{localized(R.string.account_and_model), localized(R.string.settings)},
                            index -> host.navigate(index == 0 ? "accounts" : "assistant.settings"))), 31, 28);
        }
        ui.add(homeCard, header, MATCH, 30);

        if (active) {
            ui.add(homeCard, new View(activity), 1, 10);
            homeStatusBox = ui.boxed(12);
            homeStatusBox.setBackground(ui.background(0xe6141618, 12, 0xff2a2d32));
            ui.padding(homeStatusBox, 12, 10);
            homeStatusBox.setOnClickListener(v -> host.navigate(devMode ? "dev" : "chat"));

            LinearLayout statusRow = ui.row();
            ui.gap(statusRow, 10);

            LinearLayout textCol = ui.boxed(0);
            homeStepTitle = ui.text("", 13, 0xffe0e4e8);
            ui.single(homeStepTitle);
            ui.add(textCol, homeStepTitle, MATCH, WRAP);
            ui.add(textCol, new View(activity), 1, 2);
            homeStepSubtitle = ui.text("", 11, 0xff8e949a);
            ui.single(homeStepSubtitle);
            ui.add(textCol, homeStepSubtitle, MATCH, WRAP);
            ui.flex(statusRow, textCol);
            ui.add(homeStatusBox, statusRow, MATCH, WRAP);

            ui.add(homeStatusBox, new View(activity), 1, 10);
            ui.add(homeCard, homeStatusBox, MATCH, WRAP);
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                homeAvatar.animate().scaleX(1.06f).scaleY(1.06f).setDuration(650)
                        .withEndAction(() -> {
                            if (homeAvatar != null) homeAvatar.animate().scaleX(1f).scaleY(1f).setDuration(650).start();
                        }).start();
            }
            homeCard.postDelayed(homeTicker, 1000);
        } else {
            homeStatusBox = null;
            homeStepTitle = null;
            homeStepSubtitle = null;
        }

        ui.add(homeCard, new View(activity), 1, 10);
        LinearLayout buttons = ui.row();
        String[] labels = {"Chat", localized(R.string.ui_voice), "Dev"};
        String[] glyphs = {"message", "mic", "code"};
        String[] routes = {"chat", "voice", "dev"};
        for (int i = 0; i < labels.length; i++) {
            if (i > 0) ui.gap(buttons, 8);
            String route = routes[i];
            boolean primary = i == 0;
            TextView button = ui.pill(labels[i], glyphs[i], primary, () -> host.navigate(route));
            button.setTextColor(primary ? 0xff121417 : 0xffd0d4d8);
            android.graphics.drawable.Drawable icon = button.getCompoundDrawablesRelative()[0];
            if (icon != null) {
                icon.setTint(primary ? 0xff121417 : 0xffd0d4d8);
                SpannableStringBuilder caption = new SpannableStringBuilder("  " + labels[i]);
                caption.setSpan(new android.text.style.ImageSpan(icon, android.text.style.ImageSpan.ALIGN_BOTTOM),
                        0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                button.setCompoundDrawablesRelative(null, null, null, null);
                button.setText(caption);
            }
            button.setBackground(ui.ripple(primary ? CHAT_ACCENT : CHAT_SURFACE, 14, primary ? 0 : CHAT_LINE));
            buttons.addView(button, new LinearLayout.LayoutParams(0, ui.dp(34), 1));
        }
        ui.add(homeCard, buttons, MATCH, 34);
        updateHomeDynamic();
    }

    private void updateHomeDynamic() {
        if (homeStatusText == null) return;
        if (!sending) {
            homeStatusText.setText("•  " + status());
            return;
        }
        long elapsed = runStartedAt > 0 ? Math.max(0L, (System.currentTimeMillis() - runStartedAt) / 1000L) : 0L;
        homeStatusText.setText(cancelRequested ? "•  Parando…" : "•  Executando... · " + elapsed + "s");
        if (homeStepTitle != null) {
            JSONObject latest = executionEvents.isEmpty() ? null : executionEvents.get(executionEvents.size() - 1);
            String state = chatProgress == null ? "" : chatProgress.optString("state");
            String title;
            if (cancelRequested) title = localized(R.string.interrupting_execution);
            else if ("waiting_for_approval".equals(state)) title = localized(R.string.waiting_for_your_approval);
            else {
                String activeTodo = activeTodoForm();
                if (!activeTodo.isEmpty()) title = activeTodo;
                else if (latest != null) title = executionLabel(latest);
                else if (chatProgress != null && chatProgress.optBoolean("searching")) title = localized(R.string.searching_the_web);
                else if (chatProgress != null && chatProgress.optBoolean("generating_image")) title = localized(R.string.generating_image);
                else title = localized(R.string.processing_response);
            }
            homeStepTitle.setText(title);
        }
        if (homeStepSubtitle != null) {
            int done = 0;
            for (JSONObject ev : executionEvents) if (executionStepCompleted(ev)) done++;
            String where = !focusPath.isEmpty() ? focusPath : (!focusWorkspace.isEmpty() ? focusWorkspace : "~/orbita");
            String steps = done == 1 ? localized(R.string.message_1_stage_completed) : done + localized(R.string.steps_completed);
            homeStepSubtitle.setText(where + " · " + steps);
        }
    }

    private void cancelFromHome() {
        if (!sending || cancelRequested) return;
        cancelRequested = true;
        resetSubagents();
        if (currentChat != null) currentChat.drawExecution();
        updateHomeDynamic();
        if (!pendingChatId.isEmpty()) {
            request("chat.cancel", json("id", pendingChatId), answer -> {
                if (answer.optBoolean("cancelled")) toast(localized(R.string.execution_interrupted));
            }, error -> {
                cancelRequested = false;
                updateHomeDynamic();
                toast(error);
            });
        }
    }

    private void rememberFolder(JSONObject session) {
        focusPath = session.optString("focus_path", "");
        focusWorkspace = session.optString("focus_workspace", "");
        if (!focusPath.isEmpty() && !focusWorkspace.isEmpty()) {
            prefs.edit().putString("devPath", focusPath).putString("devWorkspace", focusWorkspace)
                    .putString("devScopeSession", activeSession).apply();
        }
    }

    private void switchChat(String project, String session) {
        if (currentChat != null && !loadingChat) {
            if (currentChat.nearEnd()) chatScroll.remove(currentDraftKey);
            else chatScroll.put(currentDraftKey, currentChat.scroll.getScrollY());
        }
        if (!activeSession.isEmpty() && !messages.isEmpty() && !loadingChat) {
            ArrayList<Message> saved = new ArrayList<>(messages);
            saved.remove(pendingResponse);
            cachedMessages.put(activeSession, saved);
            if (cachedMessages.size() > 12) cachedMessages.remove(cachedMessages.keySet().iterator().next());
        }
        saveCurrentDraft();
        drafts.remove(currentDraftKey);
        if (!chatDraft.isEmpty()) drafts.put(currentDraftKey, chatDraft);
        if (drafts.size() > 20) drafts.remove(drafts.keySet().iterator().next());
        sending = false;
        cancelRequested = false;
        pendingResponse = null;
        pendingChatId = "";
        if (!activeSession.isEmpty() && (!focusWorkspace.isEmpty() || !projectWorkspace.isEmpty()))
            savedScopes.put(activeSession, json("project", chatProject, "workspace", projectWorkspace,
                    "path", projectPath, "focus_workspace", focusWorkspace, "focus_path", focusPath));
        chatGeneration++;
        projectWorkspace = "";
        projectPath = "";
        chatProject = project;
        focusPath = "";
        focusWorkspace = "";
        focusChanging = false;
        activeSession = session;
        if (devMode && !session.isEmpty()) {
            JSONObject saved = savedScopes.get(session);
            if (saved != null) {
                chatProject = saved.optString("project", project);
                projectWorkspace = saved.optString("workspace");
                projectPath = saved.optString("path");
                rememberFolder(saved);
            } else if (session.equals(prefs.getString("devScopeSession", ""))) {
                focusPath = prefs.getString("devPath", "");
                focusWorkspace = prefs.getString("devWorkspace", "");
            }
        }
        currentDraftKey = session.isEmpty() ? (devMode ? "dev:" + project : "chat") : session;
        executionEvents.clear();
        currentTodos = new JSONArray();
        monitorLogs.clear();
        chatCancelled = false;
        resetSubagents();
        executionAnchor = null;
        executionSequence = 0;
        executionExpanded = expandedActivity.contains(session);
        chatError = "";
        chatProgress = null;
        sessionUsage = null;
        lastTerminal = null;
        chatDraft = drafts.containsKey(currentDraftKey) ? drafts.get(currentDraftKey) : draftStore.read(currentDraftKey);
        retryChat = null;
        chatDisconnected = false;
        requestedPause = "";
        clearedDraft = "";
        lastSearch = "";
        messages.clear();
        if (cachedMessages.containsKey(session)) messages.addAll(cachedMessages.get(session));
        loadingChat = false;
        rememberSession();
        if (currentChat != null) {
            currentChat.editingMessage = null;
            currentChat.draft.setText(chatDraft);
            currentChat.draft.setSelection(currentChat.draft.length());
            currentChat.updateContextUsage();
            renderSessionScroll();
        }
        if (!session.isEmpty()) readHistory(true);
        else refreshUsage();
    }

    private void renderSessionScroll() {
        if (currentChat == null) return;
        Integer position = chatScroll.get(currentDraftKey);
        currentChat.render(position == null);
        long generation = chatGeneration;
        if (position != null) currentChat.scroll.post(() -> {
            if (generation == chatGeneration) currentChat.scroll.scrollTo(0, position);
        });
    }

    private String draftKey() { return chatProject + "\n" + activeSession; }

    private void rememberSession() {
        SharedPreferences.Editor editor = prefs.edit().putString(modePreference(), activeSession);
        if (!chatProject.isEmpty()) editor.putString("chat:" + chatProject, activeSession);
        editor.apply();
    }

    private void resumeLatestSession(boolean development) {
        long generation = chatGeneration;
        request("chat.sessions", json("type", development ? "dev" : "chat"), result -> {
            if (generation != chatGeneration || devMode != development || !activeSession.isEmpty() || sending || focusChanging) return;
            JSONArray sessions = array(result, "items");
            JSONObject session = sessions.optJSONObject(0);
            String previousPath = prefs.getString("devPath", "");
            for (int i = 0; development && !previousPath.isEmpty() && i < sessions.length(); i++) {
                JSONObject option = sessions.optJSONObject(i);
                if (option != null && previousPath.equals(option.optString("folderPath"))) {
                    session = option;
                    break;
                }
            }
            if (session != null) switchChat(session.isNull("project_id") ? "" : session.optString("project_id"), session.optString("id"));
        }, error -> { });
    }

    void refreshAfterTeamClose(String session) {
        if (!activeSession.equals(session) || sending) return;
        if (currentChat != null) currentChat.setTeamMode(false);
        readHistory(true);
    }

    private void readHistory(boolean force) {
        if (loadingChat || sending || activeSession.isEmpty() || (!force && !messages.isEmpty())) return;
        loadingChat = true;
        long generation = chatGeneration;
        if (currentChat != null) currentChat.updateComposer();
        request("chat.history", json("session_id", activeSession, "limit", 100), response -> {
            if (generation != chatGeneration) return;
            loadingChat = false;
            chatError = "";
            sessionUsage = response.optJSONObject("usage");
            if (currentChat != null) {
                currentChat.updateContextUsage();
                if (sessionUsage == null) refreshUsage();
            }
            JSONObject session = object(response, "session");
            if (!session.optString("type", devMode ? "dev" : "chat").equals(devMode ? "dev" : "chat")) {
                switchChat("", "");
                if (!devMode) resumeLatestSession(false);
                return;
            }
            if (devMode) {
                if (!session.isNull("project_id")) {
                    chatProject = session.optString("project_id");
                    String project = chatProject;
                    request("projects.get", json("id", project), detail -> {
                        if (generation != chatGeneration) return;
                        JSONObject selected = detail.optJSONObject("project");
                        if (selected == null) selected = detail;
                        projectWorkspace = selected.optString("root");
                        projectPath = selected.optString("path");
                        if (currentChat != null) currentChat.updateFolder();
                    }, error -> { });
                }
                rememberFolder(session);
            }
            int previousCount = messages.size();
            String previousLastId = messages.isEmpty() ? "" : messages.get(messages.size() - 1).id;
            messages.clear();
            JSONArray items = array(response, "items");
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                String text = item.optString("text");
                String role = item.optString("role");
                JSONArray files = item.optJSONArray("files");
                JSONArray pictures = item.optJSONArray(role.equals("user") ? "images" : "generated_images");
                boolean hasContent = !text.isEmpty() || (files != null && files.length() > 0)
                        || (pictures != null && pictures.length() > 0);
                if (hasContent && (role.equals("assistant") || role.equals("user"))) {
                    Message message = new Message(text, role.equals("user"), item.optLong("created_at"), item.optString("id"));
                    message.remoteFiles = files;
                    message.grounding = item.optJSONObject("grounding");
                    message.remoteImages = pictures;
                    message.memories = item.optJSONObject("memories");
                    message.canUndo = item.optBoolean("can_undo");
                    messages.add(message);
                }
            }
            String currentLastId = messages.isEmpty() ? "" : messages.get(messages.size() - 1).id;
            if (messages.size() > previousCount || !currentLastId.equals(previousLastId)) {
                chatScroll.remove(currentDraftKey);
            }
            String activeJob = response.isNull("active_job_id") ? "" : response.optString("active_job_id");
            final String sessionId = activeSession;
            if (!activeJob.isEmpty()) resumeChat(activeJob);
            else if (!response.isNull("latest_job_id")) {
                String job = response.optString("latest_job_id");
                request("chat.poll", json("id", job), latest -> {
                    if (generation != chatGeneration || sending) return;
                    updateSubagents(latest);
                    chatCancelled = isCancelledChat(latest);
                    lastTerminal = latest.optJSONObject("terminal");
                    consumeExecution(latest.optJSONArray("events"));
                    for (Message message : messages) {
                        if ((job + "-u").equals(message.id)) executionAnchor = message;
                    }
                    String state = latest.optString("state");
                    if (executionAnchor != null && (state.equals("failed") || state.equals("interrupted"))) {
                        Message failed = executionAnchor;
                        retryChat = () -> retryStored(failed);
                        chatError = latest.isNull("error") || latest.optString("error").isEmpty()
                                ? localized(R.string.unable_to_get_response) : latest.optString("error");
                    }
                    refreshSessionTeam(sessionId, generation);
                    if (currentChat != null) renderSessionScroll();
                }, error -> {
                    if (generation == chatGeneration && !sending) {
                        refreshSessionTeam(sessionId, generation);
                        if (currentChat != null) renderSessionScroll();
                    }
                });
            } else {
                refreshSessionTeam(sessionId, generation);
            }
            renderSessionScroll();
        }, error -> {
            if (generation != chatGeneration) return;
            loadingChat = false;
            chatError = error;
            if (currentChat != null) currentChat.render();
        });
    }

    void chatAccessSettings() {
        String[] labels = {localized(R.string.just_talk), localized(R.string.request_approval), localized(R.string.automatic)};
        String[] modes = {"off", "manual", "automatic"};
        String current = prefs.getString("chatAccess", "off");
        for (int i = 0; i < labels.length; i++) if (current.equals(modes[i])) labels[i] += "  ✓";
        ui.choose(localized(R.string.chat_access_to_files), labels, new String[]{"message", "check", "ai"}, index -> {
            Runnable save = () -> {
                prefs.edit().putString("chatAccess", modes[index]).apply();
                toast(localized(R.string.updated_chat_access));
            };
            if (index == 0) save.run();
            else ui.confirm(index == 1 ? localized(R.string.request_approval) : localized(R.string.automatic_execution),
                    localized(R.string.link_a_project_and_authorize_sending_results)
                            + localized(R.string.the_chosen_account_and_model_receive_only),
                    localized(R.string.enable), save);
        });
    }

    void openMemorySettings() {
        if (devMode && !activeSession.isEmpty()) {
            String session = activeSession;
            ui.choose(localized(R.string.memory_orbita_memory), new String[]{localized(R.string.ui_personal), localized(R.string.project_folder)}, index -> {
                if (index == 0) memory.open("", localized(R.string.personal_memory), null);
                else memory.open(session, localized(R.string.project_memory), null);
            });
        } else memory.open("", localized(R.string.personal_memory), null);
    }

    void attachPreview(android.graphics.Bitmap bitmap) {
        if (currentChat == null) return;
        currentChat.setMode(true, true);
        currentChat.setTab(0, true);
        ChatScreen screen = currentChat;
        long generation = chatGeneration;
        images.capture(bitmap, screen.imageCallback());
        screen.shell.postDelayed(() -> {
            if (currentChat == screen && generation == chatGeneration && screen.shell.isAttachedToWindow()) screen.focusDraft();
        }, 200);
    }

    private void send(String message, java.util.List<OrbitAssistantImages.Item> attachments,
                      java.util.List<JSONObject> files, Message anchor) {
        send(message, attachments, files, anchor, null);
    }

    private void send(String message, java.util.List<OrbitAssistantImages.Item> attachments,
                      java.util.List<JSONObject> files, Message anchor, JSONObject teamAction) {
        if (sending || loadingChat || focusChanging) return;
        if (message.trim().isEmpty() && attachments.isEmpty() && files.isEmpty()
                && (anchor == null || !anchor.hasFiles())) return;
        if (devMode && focusWorkspace.isEmpty() && projectWorkspace.isEmpty()) {
            toast(localized(R.string.choose_the_project_folder_before_uploading));
            return;
        }
        long now = System.currentTimeMillis() / 1000L;
        String submitted = message.trim().isEmpty() && !attachments.isEmpty() && files.isEmpty()
                ? localized(R.string.analyze_the_attached_images) : message.trim();
        Message user = new Message(submitted, true, now, "");
        user.localImages.addAll(attachments);
        user.localFiles.addAll(files);
        Message response = new Message("", false, now, "");
        JSONObject payload = json("text", submitted, "access", devMode ? "manual" : "off", "type", devMode ? "dev" : "chat",
                "web_search", prefs.getBoolean("webSearch", false),
                "plan_mode", devMode && prefs.getBoolean("planMode", false),
                "team_mode", devMode && (teamAction != null || prefs.getBoolean("devTeamMode", false)));
        put(payload, "native_browser", true);
        if (!attachments.isEmpty()) {
            JSONArray encoded = new JSONArray();
            for (OrbitAssistantImages.Item item : attachments) encoded.put(item.payload());
            put(payload, "images", encoded);
        }
        if (!files.isEmpty()) put(payload, "files", new JSONArray(files));
        if (teamAction != null) put(payload, "team_action", teamAction);
        if (anchor != null) put(payload, "rewind_id", anchor.id);
        if (!activeSession.isEmpty()) put(payload, "session_id", activeSession);
        if (!chatProject.isEmpty()) put(payload, "project_id", chatProject);
        put(payload, "request_id", java.util.UUID.randomUUID().toString());
        startChat(anchor == null ? "chat" : "chat.rewind", payload, user, response, anchor);
    }

    private void retryStored(Message user) {
        JSONObject payload = json("text", user.text, "access", devMode ? "manual" : "off",
                "type", devMode ? "dev" : "chat", "session_id", activeSession, "retry_id", user.id,
                "web_search", prefs.getBoolean("webSearch", false),
                "plan_mode", devMode && prefs.getBoolean("planMode", false),
                "request_id", java.util.UUID.randomUUID().toString());
        put(payload, "native_browser", true);
        if (!chatProject.isEmpty()) put(payload, "project_id", chatProject);
        startChat("chat", payload, user, new Message("", false, user.at, ""), null);
    }

    private void resumeChat(String id) {
        for (Message user : messages) {
            if (user.mine && (id + "-u").equals(user.id)) {
                startChat("chat.poll", json("id", id), user, new Message("", false, user.at, id + "-a"), null);
                return;
            }
        }
    }

    private void startChat(String action, JSONObject payload, Message user, Message response, Message anchor) {
        if (sending || loadingChat || focusChanging) return;
        if (messages.isEmpty() && currentChat != null && !action.equals("chat.poll")) {
            currentChat.departConversationBanner();
        }
        chatError = "";
        chatProgress = null;
        lastTerminal = null;
        executionEvents.clear();
        currentTodos = new JSONArray();
        monitorLogs.clear();
        chatCancelled = false;
        resetSubagents();
        String teamAction = object(payload, "team_action").optString("action");
        openTeamOnReply = teamAction.equals("reply") || teamAction.equals("discuss");
        executionAnchor = null;
        executionSequence = 0;
        executionExpanded = false;
        expandedActivity.remove(activeSession);
        retryChat = null;
        chatDisconnected = false;
        requestedPause = "";
        cancelRequested = false;
        sending = true;
        runStartedAt = System.currentTimeMillis();
        pendingChatId = "";
        drawHome();
        boolean polling = action.equals("chat.poll");
        if (polling) pendingChatId = payload.optString("id");
        pendingResponse = response;
        executionAnchor = user;
        if (anchor == null) {
            boolean newMessage = !messages.contains(user);
            if (newMessage) messages.add(user);
            messages.add(response);
            if (currentChat != null) {
                currentChat.render();
                if (newMessage) ui.chatArrival(currentChat.messageRows.get(user));
            }
        }
        host.stream(action, payload, chatCallbacks(user, response, anchor,
                () -> startChat(action, payload, user, new Message("", false, user.at, ""), anchor)));
    }

    private Stream chatCallbacks(Message user, Message response, Message anchor, Runnable resend) {
        long generation = chatGeneration;
        String preference = modePreference();
        return new Stream() {
            @Override public void started(JSONObject result) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    if (generation != chatGeneration) {
                        String detached = result.optString("session_id");
                        if (!detached.isEmpty() && prefs.getString(preference, "").isEmpty())
                            prefs.edit().putString(preference, detached).apply();
                        return;
                    }
                    pendingChatId = result.optString("id");
                    if (!pendingChatId.isEmpty()) {
                        user.id = pendingChatId + "-u";
                        response.id = pendingChatId + "-a";
                    }
                    acceptSession(result);
                    user.remoteImages = array(result, "images");
                    user.remoteFiles = array(result, "files");
                    if (user.remoteFiles.length() > 0) user.localFiles.clear();
                    if (anchor != null) applyRewind(anchor, user, response);
                    if (!messages.contains(user)) {
                        String replaced = result.optString("replaces_message_id");
                        messages.removeIf(message -> message.id.equals(user.id)
                                || (!replaced.isEmpty() && message.id.equals(replaced)));
                        messages.add(user);
                        messages.add(response);
                        executionAnchor = user;
                        if (currentChat != null) currentChat.render();
                    }
                    if (currentChat != null) currentChat.updateComposer();
                });
            }

            @Override public void progress(JSONObject result) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || generation != chatGeneration || !sending) return;
                    JSONObject previously = chatProgress;
                    chatProgress = result;
                    if (!cancelRequested && result.has("stream_text")) {
                        String streamed = result.optString("stream_text");
                        if (!streamed.equals(response.text)) {
                            response.text = streamed;
                            if (currentChat != null) currentChat.delta(response);
                        }
                    }
                    JSONArray gen = result.optJSONArray("generated_images");
                    if (gen != null && gen.length() > 0) response.remoteImages = gen;
                    if (currentChat != null) currentChat.updateThinking();
                    if (result.optJSONObject("usage") != null) {
                        sessionUsage = result.optJSONObject("usage");
                        if (currentChat != null) currentChat.updateContextUsage();
                    }
                    if (result.optJSONObject("terminal") != null) lastTerminal = result.optJSONObject("terminal");
                    boolean updated = consumeExecution(result.optJSONArray("events"));
                    updated |= updateSubagents(result);
                    if (currentChat != null) currentChat.openDiscussionWhenReady(result.optString("id"));
                    boolean changed = !controlState(previously).equals(controlState(chatProgress));
                    if (updated || changed) drawHome();
                    if (currentChat != null && (updated || changed)) {
                        if (!devMode && updated && hasChatToolActivity() && currentChat.execution.getParent() == null)
                            currentChat.render(currentChat.nearEnd());
                        else currentChat.drawExecution();
                    }
                    if (currentChat != null && changed) {
                        boolean follow = currentChat.nearEnd();
                        currentChat.updateControl();
                        if (follow) currentChat.scrollToEnd();
                    }
                });
            }

            @Override public void delta(String text) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || generation != chatGeneration || !sending || cancelRequested || text == null) return;
                    if (chatProgress != null && chatProgress.has("stream_text")) return;
                    response.text += text;
                    if (currentChat != null) currentChat.delta(response);
                });
            }

            @Override public void success(JSONObject result) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || generation != chatGeneration) return;
                    acceptSession(result);
                    if (result.optJSONObject("usage") != null) {
                        sessionUsage = result.optJSONObject("usage");
                    }
                    if (result.optJSONObject("terminal") != null) lastTerminal = result.optJSONObject("terminal");
                    consumeExecution(result.optJSONArray("events"));
                    updateSubagents(result);
                    String finalText = result.isNull("text") ? "" : result.optString("text");
                    response.text = finalText;
                    response.grounding = result.optJSONObject("grounding");
                    response.remoteImages = result.optJSONArray("generated_images");
                    response.memories = result.optJSONObject("memories");
                    response.canUndo = result.optBoolean("can_undo");
                    if (response.text.isEmpty() && (response.remoteImages == null || response.remoteImages.length() == 0))
                        messages.remove(response);
                    chatCancelled = isCancelledChat(result);
                    if (chatCancelled && finalText.isEmpty()) chatError = localized(R.string.request_interrupted);
                    if ("rejected".equals(result.optString("state"))) chatError = localized(R.string.the_local_operation_was_refused);
                    sending = false;
                    pendingResponse = null;
                    chatProgress = null;
                    pendingChatId = "";
                    drawHome();
                    if (currentChat != null) {
                        if (devMode && !chatCancelled && result.optBoolean("team_mode_started"))
                            currentChat.setTeamMode(true);
                        currentChat.finishResponse(response);
                        if (result.optBoolean("team_discussed") && !chatCancelled) currentChat.offerTeamChoice();
                        if (result.optJSONObject("usage") != null) currentChat.updateContextUsage();
                        else refreshUsage();
                    }
                    if (!chatCancelled && !response.id.isEmpty() && !response.text.isEmpty())
                        refreshMemory(response, generation, 0);
                });
            }

            @Override public void failure(String error) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed() || generation != chatGeneration) return;
                    messages.remove(response);
                    String id = pendingChatId;
                    String state = chatProgress == null ? "" : chatProgress.optString("state");
                    if (state.equals("failed") || state.equals("interrupted") || state.equals("error"))
                        retryChat = () -> retryStored(user);
                    else if (!id.isEmpty()) {
                        chatDisconnected = true;
                        retryChat = () -> resumeChat(id);
                    }
                    else retryChat = resend;
                    sending = false;
                    pendingResponse = null;
                    chatProgress = null;
                    pendingChatId = "";
                    drawHome();
                    chatError = error == null || error.trim().isEmpty() ? localized(R.string.unable_to_get_response) : error;
                    if (currentChat != null) currentChat.finishResponse(response);
                });
            }
        };
    }

    private JSONObject executionTeam = new JSONObject();

    void addTeamMarkdown(LinearLayout container, String source) {
        if (source.isEmpty()) return;
        String[] lines = source.split("\n", -1);
        StringBuilder prose = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            boolean table = i + 1 < lines.length && lines[i].startsWith("|")
                    && lines[i + 1].matches("[| :\\-]+") && lines[i + 1].contains("---");
            if (!table) {
                if (prose.length() > 0) prose.append('\n');
                prose.append(lines[i]);
                continue;
            }
            addTeamProse(container, prose.toString());
            prose.setLength(0);
            LinearLayout grid = ui.column();
            grid.setBackground(ui.background(SURFACE, 8, BORDER));
            addTeamTableRow(grid, lines[i], true);
            i += 2;
            while (i < lines.length && lines[i].startsWith("|")) {
                ui.add(grid, ui.line(), MATCH, 1);
                addTeamTableRow(grid, lines[i++], false);
            }
            i--;
            android.widget.HorizontalScrollView horizontal = new android.widget.HorizontalScrollView(activity);
            horizontal.setFillViewport(true);
            horizontal.addView(grid);
            ui.gap(container, 7);
            ui.add(container, horizontal, MATCH, WRAP);
            ui.gap(container, 7);
        }
        addTeamProse(container, prose.toString());
    }

    private void addTeamProse(LinearLayout container, String source) {
        String content = source.trim();
        if (content.isEmpty()) return;
        TextView text = ui.text(content, 13, BODY);
        text.setLineSpacing(ui.dp(3), 1.05f);
        if (currentChat != null) {
            if (currentChat.addCodeBlocks(container, content, MATCH, null)) return;
            currentChat.applyMarkdown(text, content, null);
        }
        text.setTextIsSelectable(true);
        ui.add(container, text, MATCH, WRAP);
    }

    private void addTeamTableRow(LinearLayout grid, String line, boolean heading) {
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        String[] cells = line.replaceFirst("^\\|", "").replaceFirst("\\|\\s*$", "").split("\\|", -1);
        for (String cell : cells) {
            if (row.getChildCount() > 0) ui.add(row, ui.line(), 1, MATCH);
            TextView text = ui.text(cell.trim(), 12, heading ? TEXT : BODY);
            if (currentChat != null) currentChat.applyMarkdown(text, cell.trim(), null);
            if (heading) text.setTypeface(text.getTypeface(), Typeface.BOLD);
            ui.padding(text, 9, 7);
            ui.add(row, text, 115, WRAP);
        }
        ui.add(grid, row, WRAP, WRAP);
    }

    private void resetSubagents() {
        subagents = new JSONArray();
        subagentJobId = "";
        executionTeam = new JSONObject();
        openingTeamSheet = false;
        if (currentChat != null && currentChat.subagentSheet != null) {
            currentChat.subagentSheet.dismiss();
            currentChat.subagentSheet = null;
        }
    }

    void syncTeamState(String jobId, JSONArray latest, JSONObject team) {
        if (jobId == null || jobId.isEmpty() || cancelRequested) return;
        JSONArray safeAgents = latest == null ? new JSONArray() : latest;
        JSONObject safeTeam = team == null ? new JSONObject() : team;
        if (jobId.equals(subagentJobId)
                && subagents.toString().equals(safeAgents.toString())
                && executionTeam.toString().equals(safeTeam.toString())) return;
        subagents = safeAgents;
        executionTeam = safeTeam;
        subagentJobId = jobId;
        drawHome();
        if (currentChat != null) currentChat.drawExecution();
    }

    private void refreshSessionTeam(String session, long generation) {
        if (!devMode || session == null || session.isEmpty() || sending) return;
        request("chat.team", json("session_id", session), reply -> {
            if (generation != chatGeneration || sending || !session.equals(activeSession) || !devMode) return;
            JSONObject team = reply.optJSONObject("team");
            if (team != null) {
                syncTeamState(reply.optString("id"), array(reply, "subagents"), team);
            }
        }, error -> { });
    }

    private boolean updateSubagents(JSONObject result) {
        if (cancelRequested || isCancelledChat(result) || "stopping".equals(result.optString("state"))) {
            boolean changed = !subagentJobId.isEmpty();
            if (changed) resetSubagents();
            return changed;
        }
        JSONArray latest = array(result, "subagents");
        JSONObject team = object(result, "team");
        if (subagents.toString().equals(latest.toString()) && executionTeam.toString().equals(team.toString())) return false;
        subagents = latest;
        executionTeam = team;
        subagentJobId = result.optString("id");
        if (currentChat != null && currentChat.subagentSheet != null) {
            currentChat.subagentSheet.update(subagentJobId, latest, team);
        }
        return true;
    }

    private static boolean isCancelledChat(JSONObject result) {
        String state = result.optString("state");
        return state.equals("cancelled") || state.equals("canceled");
    }

    private void applyRewind(Message anchor, Message user, Message response) {
        int position = messages.indexOf(anchor);
        if (position < 0) return;
        ArrayList<Message> discarded = new ArrayList<>(messages.subList(position, messages.size()));
        discarded.remove(user);
        discarded.remove(response);
        long generation = chatGeneration;
        if (currentChat != null) currentChat.animateDiscard(discarded);
        messages.removeAll(discarded);
        if (devMode && currentChat != null) {
            currentChat.dev.refreshFilesAndGit();
            toast(localized(R.string.files_restored_to_this_point));
        }
        if (currentChat != null) currentChat.shell.postDelayed(() -> {
            if (generation == chatGeneration && sending) currentChat.render();
        }, android.animation.ValueAnimator.areAnimatorsEnabled() ? 160 : 0);
    }

    private void refreshUsage() {
        long generation = chatGeneration;
        JSONObject payload = json("scope", devMode ? "dev" : "chat");
        if (!activeSession.isEmpty()) put(payload, "session_id", activeSession);
        request("chat.usage", payload, result -> {
            if (generation != chatGeneration) return;
            sessionUsage = result;
            if (currentChat != null) currentChat.updateContextUsage();
        }, error -> { });
    }

    private void refreshMemory(Message response, long generation, int attempt) {
        if (currentChat == null || attempt >= 3) return;
        currentChat.shell.postDelayed(() -> {
            if (generation != chatGeneration || response.id.isEmpty() || !messages.contains(response)) return;
            request("chat.poll", json("id", response.id.substring(0, response.id.length() - 2)), result -> {
                if (generation != chatGeneration || !messages.contains(response)) return;
                JSONObject memoryStatus = result.optJSONObject("memories");
                String previous = response.memories == null ? "" : response.memories.toString();
                if (memoryStatus != null && !memoryStatus.toString().equals(previous)) {
                    response.memories = memoryStatus;
                    currentChat.pulseMemory = response;
                    currentChat.render(currentChat.nearEnd());
                    currentChat.pulseMemory = null;
                }
                if (memoryStatus == null || !memoryStatus.has("saved")) refreshMemory(response, generation, attempt + 1);
            }, error -> { });
        }, attempt == 0 ? 500 : 1200);
    }

    private boolean consumeExecution(JSONArray events) {
        boolean changed = false;
        for (int i = 0; events != null && i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event == null || event.optLong("seq") <= executionSequence) continue;
            executionSequence = event.optLong("seq");
            String type = event.optString("type");
            if (type.equals("plan.approved") && sending && devMode) {
                prefs.edit().putBoolean("planMode", false).apply();
                if (currentChat != null) currentChat.updatePlan();
                changed = true;
                continue;
            }
            if (type.equals("account.switched") && currentChat != null) currentChat.showAccountSwitch(event.optString("text"));
            if (type.equals("usage")) {
                try {
                    sessionUsage = new JSONObject(event.optString("text"));
                    if (currentChat != null) currentChat.updateContextUsage();
                } catch (JSONException ignored) {}
                continue;
            }
            if (type.equals("monitor.event")) {
                try {
                    JSONObject update = new JSONObject(event.optString("text"));
                    String id = update.optString("id");
                    OrbitMonitorLog log = monitorLogs.get(id);
                    if (log == null) {
                        log = new OrbitMonitorLog(ui, update);
                        monitorLogs.put(id, log);
                    }
                    log.update(update);
                    changed = true;
                } catch (JSONException ignored) {}
                continue;
            }
            if (type.equals("todo.updated")) {
                try {
                    JSONObject parsed = new JSONObject(event.optString("text"));
                    currentTodos = array(parsed, "todos");
                    changed = true;
                } catch (JSONException ignored) {}
                continue;
            }
            if (!type.startsWith("tool.") && !type.startsWith("subagent.") && !type.startsWith("workspace.") && !type.equals("workspace") && !type.equals("approval.auto")) continue;
            JSONObject tool = toolDetail(event);
            int previous = -1;
            if (tool != null) {
                for (int row = executionEvents.size() - 1; row >= 0; row--) {
                    JSONObject earlier = toolDetail(executionEvents.get(row));
                    if (earlier != null && earlier.optString("id").equals(tool.optString("id"))) {
                        previous = row;
                        break;
                    }
                }
            }
            if (previous >= 0) executionEvents.set(previous, event);
            else executionEvents.add(event);
            changed = true;
        }
        return changed;
    }

    private boolean hasChatToolActivity() {
        if (!monitorLogs.isEmpty()) return true;
        for (JSONObject event : executionEvents) {
            JSONObject tool = toolDetail(event);
            if (tool == null) continue;
            String name = tool.optString("name");
            if (name.startsWith("mcp_") || name.endsWith("_skills") || name.equals("read_skill")
                    || name.endsWith("_mcp_resource") || name.endsWith("_mcp_resources")
                    || name.equals("refresh_mcp_tools") || name.equals("monitor") || name.equals("task_stop")
                    || name.startsWith("memory_") || name.startsWith("termux_")
                    || name.equals("generate_image") || name.equals("run_terminal")
                    || name.equals("web_fetch") || name.equals("todo_write") || name.startsWith("cron_")
                    || name.equals("push_notification") || name.endsWith("_worktree")
                    || name.equals("list_files") || name.equals("read_file") || name.equals("search_files"))
                return true;
        }
        return currentTodos != null && currentTodos.length() > 0;
    }

    private String activeTodoForm() {
        for (int i = 0; currentTodos != null && i < currentTodos.length(); i++) {
            JSONObject item = currentTodos.optJSONObject(i);
            if (item != null && "in_progress".equals(item.optString("status"))) {
                String active = item.optString("activeForm").trim();
                return active.isEmpty() ? item.optString("content").trim() : active;
            }
        }
        return "";
    }

    private static JSONObject toolDetail(JSONObject event) {
        if (event == null || !event.optString("type").startsWith("tool.")) return null;
        try { return new JSONObject(event.optString("text")); }
        catch (JSONException ignored) { return null; }
    }

    private static String toolLabel(JSONObject detail) {
        String target = detail.optString("target");
        boolean done = detail.optString("state").equals("completed");
        String verb;
        switch (detail.optString("name")) {
            case "browser_search": verb = localized(R.string.searching_the_web_3); break;
            case "browser_open":
            case "browser_navigate": verb = localized(R.string.open_agent_browser); break;
            case "browser_observe":
            case "browser_status": verb = localized(R.string.browser_checking_page); break;
            case "delete_file": verb = done ? localized(R.string.ui_deleted) : localized(R.string.ui_deleting); break;
            case "memory_recall": verb = done ? localized(R.string.checked_your_memory) : localized(R.string.querying_memory); break;
            case "memory_store": verb = done ? localized(R.string.saved_a_memory) : localized(R.string.saving_memory); break;
            case "list_mcp_resources":
            case "read_mcp_resource": verb = localized(R.string.mcp_resources_activity); break;
            case "refresh_mcp_tools": verb = localized(R.string.mcp_refresh_activity); break;
            case "list_skills":
            case "propose_skills":
            case "read_skill": verb = localized(R.string.skills_activity); break;
            case "monitor": verb = localized(R.string.monitor_title); break;
            case "task_stop": verb = localized(R.string.monitor_stop); break;
            case "mcp_tools": verb = done ? localized(R.string.listed_tools_mcp) : localized(R.string.listing_mcp_tools); break;
            case "mcp_call": verb = done ? localized(R.string.ui_used_mcp_tool) : localized(R.string.ui_calling_mcp_tool); break;
            case "termux_ls": verb = done ? localized(R.string.listed_folder) : localized(R.string.listing_folder); break;
            case "termux_read": verb = done ? localized(R.string.read_file) : localized(R.string.reading_file); break;
            case "termux_find": verb = done ? localized(R.string.ui_searched_termux) : localized(R.string.ui_searching_termux); break;
            case "termux_shell": verb = done ? localized(R.string.ui_ran_in_termux) : localized(R.string.ui_running_in_termux); break;
            case "create_file": verb = done ? localized(R.string.ui_created) : localized(R.string.ui_creating); break;
            case "write_file": verb = done ? localized(R.string.ui_wrote) : localized(R.string.ui_writing); break;
            case "edit_file":
            case "edit_files": verb = done ? localized(R.string.ui_edited) : localized(R.string.ui_editing); break;
            case "read_files":
            case "read_file": verb = done ? localized(R.string.ui_read) : localized(R.string.ui_reading); break;
            case "list_files": verb = done ? localized(R.string.ui_listed) : localized(R.string.ui_listing); break;
            case "search_web": verb = done ? localized(R.string.searched_the_web) : localized(R.string.searching_the_web_2); break;
            case "web_fetch": verb = done ? localized(R.string.read_page) : localized(R.string.reading_page); break;
            case "todo_write": verb = done ? localized(R.string.ui_updated_plan) : localized(R.string.ui_updating_plan); break;
            case "cron_create": verb = done ? localized(R.string.scheduled_task) : localized(R.string.scheduling_task); break;
            case "cron_list": verb = done ? localized(R.string.ui_listed_schedules) : localized(R.string.ui_listing_schedules); break;
            case "cron_delete": verb = done ? localized(R.string.ui_removed_schedule) : localized(R.string.ui_removing_schedule); break;
            case "push_notification": verb = done ? localized(R.string.sent_notification) : localized(R.string.sending_notification); break;
            case "enter_worktree": verb = done ? localized(R.string.ui_entered_worktree) : localized(R.string.ui_creating_worktree); break;
            case "exit_worktree": verb = done ? localized(R.string.ui_closed_worktree) : localized(R.string.ui_closing_worktree); break;
            case "generate_image": verb = done ? localized(R.string.generated_image) : localized(R.string.generating_image_2); break;
            case "search_files": verb = done ? localized(R.string.ui_searched) : localized(R.string.ui_searching); break;
            case "run_terminal": verb = done ? localized(R.string.ui_ran) : localized(R.string.ui_running); break;
            case "run_build": verb = done ? localized(R.string.ui_built) : localized(R.string.ui_building); break;
            case "run_tests": verb = done ? localized(R.string.ui_ran_tests) : localized(R.string.ui_running_tests); break;
            case "git_commit": verb = done ? localized(R.string.ui_committed) : localized(R.string.ui_committing); break;
            case "git_status": verb = done ? localized(R.string.ui_checked_git_status) : localized(R.string.ui_checking_git_status); break;
            case "git_diff": verb = done ? localized(R.string.ui_read_diff) : localized(R.string.ui_reading_diff); break;
            case "git_log": verb = done ? localized(R.string.read_the_history_git) : localized(R.string.reading_history_git); break;
            case "git_branches": verb = done ? localized(R.string.ui_listed_branches) : localized(R.string.ui_listing_branches); break;
            case "git_branch": verb = done ? localized(R.string.ui_created_branch) : localized(R.string.ui_creating_branch); break;
            case "git_switch": verb = done ? localized(R.string.switched_branches) : localized(R.string.switching_branches); break;
            case "restore_checkpoint": verb = done ? localized(R.string.ui_restored_checkpoint) : localized(R.string.ui_restoring_checkpoint); break;
            case "list_checkpoints": verb = done ? localized(R.string.ui_listed_checkpoints) : localized(R.string.ui_listing_checkpoints); break;
            case "TeamCreate": verb = localized(R.string.team_create_title); break;
            case "TeamDiscuss": verb = localized(R.string.team_discuss_activity); break;
            case "TeamDelete": verb = localized(R.string.team_close_title); break;
            case "SendMessage": verb = localized(R.string.team_assign_title); break;
            case "invoke_subagent": verb = done ? localized(R.string.delegate_task) : localized(R.string.delegating_task); break;
            case "ask_user": verb = done ? localized(R.string.received_the_decision) : localized(R.string.requesting_decision); break;
            case "enter_plan_mode": verb = localized(done ? R.string.plan_enabled : R.string.plan_entering); break;
            case "exit_plan_mode": verb = localized(done ? R.string.plan_presented : R.string.plan_finalizing); break;
            default: verb = detail.optString("name").replace('_', ' ');
        }
        if (!done && !detail.optString("state").equals("running")) verb = localized(R.string.not_completed) + verb;
        return verb + (target.isEmpty() ? "" : " " + target);
    }

    static String executionLabel(JSONObject event) {
        JSONObject detail = toolDetail(event);
        if (detail != null) return toolLabel(detail);
        String name = event.optString("text");
        switch (event.optString("type")) {
            case "tool.started": return localized(R.string.ui_using_tool) + name;
            case "tool.completed": return localized(R.string.ui_tool_finished) + name;
            case "subagent.paused": return localized(R.string.subagent_paused_by_quota) + name;
            case "subagent.start": return localized(R.string.ui_subagent_started) + name;
            case "subagent.complete": return localized(R.string.subagent_completed) + name;
            case "subagent.failed": return localized(R.string.ui_subagent_failed) + name;
            case "subagent.cancelled": return localized(R.string.interrupted_subagent) + name;
            case "approval.auto": return localized(R.string.ui_automatically_approved) + operationName(name);
            case "workspace.started": return localized(R.string.ui_running_in_workspace) + name;
            case "workspace.completed": return localized(R.string.step_completed) + name;
            case "workspace.failed": return localized(R.string.ui_step_interrupted) + name;
            case "workspace":
                int divider = name.indexOf(" · ");
                if (divider < 0) return name;
                return name.substring(0, divider) + " · " + operationName(name.substring(divider + 3));
            default: return name;
        }
    }

    static boolean executionStepCompleted(JSONObject event) {
        JSONObject detail = toolDetail(event);
        if (detail != null) return detail.optString("state").equals("completed");
        String type = event.optString("type");
        return type.endsWith("completed") || type.endsWith("complete")
                || event.optString("text").startsWith(localized(R.string.completed));
    }

    private static String operationName(String action) {
        switch (action) {
            case "files.list": return localized(R.string.list_files);
            case "files.read": return localized(R.string.read_file_2);
            case "files.search": return localized(R.string.search_content);
            case "files.mkdir": return localized(R.string.create_folder);
            case "files.write": return localized(R.string.write_file);
            case "files.move": return localized(R.string.move_file);
            case "workspace.build.start": return localized(R.string.compile_project);
            case "workspace.test.start": return localized(R.string.ui_run_tests_2);
            case "files.edit.batch": return localized(R.string.edit_batch_files);
            case "files.restore.checkpoint": return localized(R.string.ui_restore_checkpoint);
            case "workspace.terminal.run": return localized(R.string.run_in_terminal);
            case "workspace.git.commit": return localized(R.string.create_commit);
            case "workspace.git.branch": return localized(R.string.create_branch);
            default: return action;
        }
    }

    private void acceptSession(JSONObject result) {
        String id = result.optString("session_id");
        if (!id.isEmpty()) {
            if (activeSession.isEmpty()) {
                moveUnboundAttachments(id);
                if (!currentDraftKey.equals(id)) {
                    draftHandler.removeCallbacks(persistDraft);
                    draftStore.save(currentDraftKey, "");
                    drafts.remove(currentDraftKey);
                    currentDraftKey = id;
                    saveCurrentDraft();
                }
            }
            activeSession = id;
            rememberSession();
        }
    }

    private void moveUnboundAttachments(String session) {
        if (session.isEmpty() || session.equals(currentDraftKey)) return;
        ArrayList<JSONObject> files = fileDrafts.get(currentDraftKey);
        ArrayList<OrbitAssistantImages.Item> pictures = attachmentDrafts.get(currentDraftKey);
        ArrayList<JSONObject> savedFiles = fileDrafts.get(session);
        ArrayList<OrbitAssistantImages.Item> savedPictures = attachmentDrafts.get(session);
        if (files != null && !files.isEmpty() && (savedFiles == null || savedFiles.isEmpty())) {
            fileDrafts.put(session, fileDrafts.remove(currentDraftKey));
        }
        if (pictures != null && !pictures.isEmpty() && (savedPictures == null || savedPictures.isEmpty())) {
            attachmentDrafts.put(session, attachmentDrafts.remove(currentDraftKey));
        }
    }

    private void sessionList() {
        boolean development = devMode;
        long generation = chatGeneration;
        new OrbitConversationHistory(this, development, activeSession, chatProject, session -> {
            if (generation != chatGeneration || development != devMode) return;
            String project = session.isNull("project_id") ? "" : session.optString("project_id");
            if (!activeSession.equals(session.optString("id"))) switchChat(project, session.optString("id"));
            if (development && currentChat != null) currentChat.setTab(0, true);
        }, () -> {
            if (generation == chatGeneration && development == devMode) switchChat("", "");
        });
    }

    private static final Pattern CODE_FENCE = Pattern.compile(
            "(?m)^ {0,3}(" + OrbitChatMarkdown.FENCE_MARKER + ")[ \\t]*([A-Za-z0-9_+.-]*)[ \\t]*\\r?\\n");

    static final int CHAT_CANVAS = 0xff0a0a0b;
    static final int CHAT_SURFACE = 0xff0f0f11;
    static final int CHAT_LINE = 0xff29292c;
    static final int CHAT_ACCENT = 0xffededed;
    static final int CHAT_SELECTED = 0xff272729;

    private class ChatScreen {
        final OrbitAssistantViewVisual.Backdrop shell = backdrop();
        final LinearLayout frame = columnOver(shell);
        final ScrollView scroll = ui.scroll();
        final LinearLayout feed = ui.column();
        final FrameLayout timeline = new FrameLayout(activity);
        final EditText draft = ui.field(localized(R.string.ask_orbita), "", true);
        final TextView statusText = ui.text("", 11, MUTED);
        final FrameLayout sendControl = new FrameLayout(activity);
        final LinearLayout approvals = ui.column();
        final LinearLayout browserDock = ui.column();
        String expandedBrowserSession = "";
        final LinearLayout execution = ui.column();
        final TextView executionHeadline = ui.title("", 12);
        private OrbitSubagentSheet subagentSheet;
        final TextView subagentButton = ui.title(localized(R.string.ui_subagents), 12);
        final TextView wakeupButton = ui.button("", this::showWakeup);
        final View executionDot = ui.runningDot();
        final LinearLayout todoBox = ui.column();
        private JSONArray renderedTodos;
        final LinearLayout executionLog = ui.column();
        final LinearLayout monitorCards = ui.column();
        final ScrollView executionViewport = ui.scroll();
        final ImageView executionChevron = ui.icon("down", 14, TEXT);
        final LinearLayout footer = ui.row();
        final LinearLayout composer = ui.column();
        final LinearLayout attachmentRow = ui.row();
        final android.widget.HorizontalScrollView attachmentStrip = new android.widget.HorizontalScrollView(activity);
        final LinearLayout editBar = ui.row();
        final TextView accountNotice = ui.text("", 12, TEXT);
        Message editingMessage;
        Message pulseMemory;
        String rulesSession = "";
        boolean rulesActive;
        int accountNoticeGeneration;
        String chatModelLabel = "";
        String devModelLabel = "";
        final TextView folderButton = ui.pill(localized(R.string.folder), "folder", false, this::recentFolders);
        final TextView runButton = ui.pill(localized(R.string.ui_run_2), "play", true, this::runProject);
        final ImageView jump = ui.icon("down", 19, TEXT);
        final LinearLayout thinking = ui.row();
        final OrbitAssistantViewVisual.OrbitDotsView thinkingDots = new OrbitAssistantViewVisual.OrbitDotsView(activity);
        final OrbitAssistantViewVisual.ShimmerLabel thinkingLabel = new OrbitAssistantViewVisual.ShimmerLabel(activity);
        final TextView thinkingQuery = ui.text("", 11, MUTED);
        final ImageView thinkingIcon = ui.icon("search", 14, TEXT);
        final LinearLayout planBanner = ui.row();
        final TextView planBannerText = ui.title("", 11);
        final android.widget.ProgressBar planSpinner = new android.widget.ProgressBar(activity, null,
                android.R.attr.progressBarStyleSmall);
        android.app.Dialog activePlanDialog;
        String activePlanRequestId = "";
        String pendingPlanDecision = "";
        boolean jumpVisible;
        Message animatedMessage;
        final ImageView mic = ui.iconButton("mic", localized(R.string.dictate_message), 18, this::dictation);
        final FrameLayout modeToggle = new FrameLayout(activity);
        final View modeSelection = new View(activity);
        final TextView[] modes = new TextView[2];
        final FrameLayout tabs = new FrameLayout(activity);
        final View tabSelection = new View(activity);
        final TextView[] tabLabels = new TextView[4];
        final LinearLayout devActions = ui.row();
        final FrameLayout body = new FrameLayout(activity);
        final LinearLayout conversation = ui.column();
        final java.util.IdentityHashMap<Message, TextView> contents = new java.util.IdentityHashMap<>();
        final java.util.IdentityHashMap<Message, LinearLayout> messageRows = new java.util.IdentityHashMap<>();
        final OrbitAssistantDev dev;
        String composerGlyph = "";
        boolean composerReady;
        int tab;

        ChatScreen(String initial) {
            dev = new OrbitAssistantDev(OrbitAssistantView.this, this::recentFolders, this::askFile, () -> chooseModelFor("dev"),
                    this::openContextSheet, running -> runButton.setText(running ? localized(R.string.see_preview) : localized(R.string.ui_run_2)));
            shell.setBackgroundColor(CHAT_CANVAS);
            LinearLayout masthead = ui.column();
            ui.padding(masthead, 14, 6);

            FrameLayout top = new FrameLayout(activity);
            LinearLayout identity = ui.column();
            identity.setGravity(Gravity.CENTER_HORIZONTAL);
            View mark = ui.moon(24);
            mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            ui.add(identity, mark, 29, 29);
            ui.add(identity, ui.title("Órbita", 21), WRAP, WRAP);
            statusText.setTextColor(MUTED);
            statusText.setGravity(Gravity.CENTER);
            ui.single(statusText);
            statusText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            statusText.setOnClickListener(view -> reconnect.run());
            ui.add(identity, statusText, WRAP, WRAP);
            top.addView(identity, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
            top.addView(ui.iconButton("lyrics", localized(R.string.previous_conversations), 19,
                    OrbitAssistantView.this::sessionList),
                    new FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.START | Gravity.CENTER_VERTICAL));
            top.addView(ui.iconButton("dots_h", localized(R.string.conversation_options), 19, this::menu),
                    new FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.END | Gravity.CENTER_VERTICAL));
            ui.add(masthead, top, MATCH, 76);

            LinearLayout toolbar = ui.row();
            toolbar.setGravity(Gravity.CENTER_VERTICAL);
            buildSelector(modeToggle, modeSelection, modes, new String[]{"Chat", "Dev"}, this::selectMode, true);
            ui.add(toolbar, modeToggle, 118, 37);
            ui.gap(toolbar, 9);
            devActions.setGravity(Gravity.CENTER_VERTICAL);
            folderButton.setGravity(Gravity.CENTER_VERTICAL);
            devActions.addView(folderButton, new LinearLayout.LayoutParams(0, ui.dp(36), 1));
            ui.gap(devActions, 6);
            ui.add(devActions, runButton, WRAP, 36);
            ui.flex(toolbar, devActions);
            ui.add(masthead, toolbar, MATCH, 46);
            ui.add(frame, masthead, MATCH, WRAP);

            accountNotice.setBackground(ui.background(CHAT_SURFACE, 12, CHAT_LINE));
            ui.padding(accountNotice, 12, 6);
            accountNotice.setVisibility(View.GONE);
            ui.add(frame, accountNotice, MATCH, WRAP);

            buildSelector(tabs, tabSelection, tabLabels, new String[]{localized(R.string.ui_agent), localized(R.string.files_2), "Terminal", "Git"},
                    index -> setTab(index, true), false);

            feed.setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(8));
            scroll.addView(feed, new ScrollView.LayoutParams(MATCH, WRAP));
            timeline.addView(scroll, new FrameLayout.LayoutParams(MATCH, MATCH));
            FrameLayout.LayoutParams jumpLayout = new FrameLayout.LayoutParams(ui.dp(38), ui.dp(38),
                    Gravity.BOTTOM | Gravity.RIGHT);
            jumpLayout.bottomMargin = ui.dp(10);
            jumpLayout.rightMargin = ui.dp(13);
            jump.setContentDescription(localized(R.string.go_to_the_end));
            ui.clickable(jump, CHAT_SELECTED, 15, CHAT_LINE, this::scrollToEnd);
            ui.tactile(jump);
            timeline.addView(jump, jumpLayout);
            jump.setVisibility(View.GONE);
            scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> updateJump());
            scroll.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> updateJump());
            ui.flex(conversation, timeline);
            buildExecution();

            ui.padding(thinking, 10, 4);
            thinking.setBackground(ui.background(CHAT_SURFACE, 12, CHAT_LINE));
            ui.add(thinking, thinkingIcon, 18, 23);
            ui.add(thinking, thinkingDots, WRAP, WRAP);
            thinkingLabel.setMaxLines(2);
            thinkingLabel.setEllipsize(TextUtils.TruncateAt.END);
            thinkingLabel.setPulseView(thinkingIcon);
            ui.gap(thinking, 6);
            ui.add(thinking, thinkingLabel, WRAP, WRAP);
            ui.gap(thinking, 6);
            ui.single(thinkingQuery);
            ui.flex(thinking, thinkingQuery);
            LinearLayout.LayoutParams thinkingLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
            thinkingLayout.setMargins(ui.dp(13), ui.dp(3), ui.dp(13), ui.dp(3));
            conversation.addView(thinking, thinkingLayout);
            thinking.setVisibility(View.GONE);
            thinkingIcon.setVisibility(View.GONE);
            planBanner.setBackground(ui.background(SURFACE, 10, BORDER));
            ui.padding(planBanner, 10, 7);
            ui.add(planBanner, ui.icon("plan", 14, TEXT), 16, 16);
            ui.gap(planBanner, 8);
            ui.flex(planBanner, planBannerText);
            ui.gap(planBanner, 8);
            TextView planModeLabel = ui.text(localized(R.string.plan_read_only), 10, MUTED);
            ui.add(planBanner, planModeLabel, WRAP, WRAP);
            planSpinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(TEXT));
            planSpinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams spinnerLp = new LinearLayout.LayoutParams(ui.dp(13), ui.dp(13));
            spinnerLp.leftMargin = ui.dp(8);
            planBanner.addView(planSpinner, spinnerLp);
            planBanner.setVisibility(View.GONE);
            LinearLayout.LayoutParams planBannerLp = new LinearLayout.LayoutParams(MATCH, WRAP);
            planBannerLp.setMargins(ui.dp(12), 0, ui.dp(12), ui.dp(5));
            conversation.addView(planBanner, planBannerLp);
            updatePlan();
            request("providers.list", json(), result -> {
                updateChatModel(OrbitModelPicker.formatSelectionLabel(result, "chat"));
                updateDevModel(OrbitModelPicker.formatSelectionLabel(result, "dev"));
                refreshUsage();
            }, error -> { });

            attachmentStrip.setHorizontalScrollBarEnabled(false);
            attachmentStrip.addView(attachmentRow);
            ui.padding(attachmentRow, 8, 4);
            ui.padding(editBar, 13, 0);
            ui.flex(editBar, ui.text(localized(R.string.editing_message), 11, MUTED));
            ui.add(editBar, ui.pill(localized(R.string.cancel), "close", false, () -> {
                editingMessage = null;
                draft.setText(chatDraft);
                draft.setSelection(draft.length());
                updateComposer();
            }), WRAP, 27);
            ui.add(conversation, editBar, MATCH, 31);
            ui.padding(footer, 2, 0);
            footer.setGravity(Gravity.CENTER_VERTICAL);
            ui.padding(composer, 0, 0);
            android.graphics.drawable.GradientDrawable composerBg = ui.background(CHAT_SURFACE, 24, CHAT_LINE);
            composer.setBackground(composerBg);
            View attachmentsButton = plus();
            ui.add(footer, attachmentsButton, 44, 44);
            ui.gap(footer, 5);

            draft.setText(initial);
            draft.setSelectAllOnFocus(false);
            draft.setGravity(Gravity.CENTER_VERTICAL);
            draft.setMinLines(1);
            draft.setMaxLines(5);
            draft.setMinHeight(ui.dp(42));
            draft.setTextSize(14);
            draft.setPadding(0, ui.dp(8), 0, ui.dp(8));
            draft.setOnFocusChangeListener((view, focused) -> {
                ui.animateBorder(composerBg, focused ? CHAT_LINE : BORDER_FOCUS,
                        focused ? BORDER_FOCUS : CHAT_LINE, 180);
                if (focused && nearEnd()) scroll.post(this::scrollToEnd);
            });
            draft.setBackgroundColor(Color.TRANSPARENT);
            draft.setImeOptions(EditorInfo.IME_ACTION_SEND);
            draft.setOnEditorActionListener((view, action, event) -> {
                if (action != EditorInfo.IME_ACTION_SEND) return false;
                if (hasDraft()) submitDraft();
                return true;
            });
            draft.setOnKeyListener((view, code, event) -> {
                if (code != android.view.KeyEvent.KEYCODE_ENTER || !event.isCtrlPressed()) return false;
                if (event.getAction() == android.view.KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) submitDraft();
                return true;
            });
            draft.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    if (editingMessage == null) {
                        chatDraft = s.toString();
                        draftHandler.removeCallbacks(persistDraft);
                        if (chatDraft.isEmpty()) saveCurrentDraft();
                        else draftHandler.postDelayed(persistDraft, 450);
                    }
                    updateComposer();
                }
                @Override public void afterTextChanged(Editable editable) { }
            });
            ui.flex(footer, draft);
            ui.add(footer, mic, 46, 46);
            ui.add(footer, sendControl, 46, 46);
            ui.add(composer, footer, MATCH, WRAP);
            LinearLayout.LayoutParams footerLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
            footerLayout.setMargins(ui.dp(12), ui.dp(3), ui.dp(12), ui.dp(9));
            LinearLayout.LayoutParams browserLayout = new LinearLayout.LayoutParams(MATCH, WRAP);
            browserLayout.setMargins(ui.dp(12), ui.dp(3), ui.dp(12), ui.dp(3));
            browserDock.setVisibility(View.GONE);
            conversation.addView(browserDock, browserLayout);
            ui.add(conversation, attachmentStrip, MATCH, WRAP);
            conversation.addView(composer, footerLayout);
            body.addView(conversation, new FrameLayout.LayoutParams(MATCH, MATCH));
            body.addView(dev.surface, new FrameLayout.LayoutParams(MATCH, MATCH));
            ui.flex(frame, body);
            LinearLayout.LayoutParams dock = new LinearLayout.LayoutParams(MATCH, ui.dp(60));
            dock.setMargins(ui.dp(12), 0, ui.dp(12), ui.dp(7));
            frame.addView(tabs, dock);
            shell.setFocusableInTouchMode(true);
            shell.requestFocus();
            shell.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View view) { dev.setAttached(true); }
                @Override public void onViewDetachedFromWindow(View view) { dev.setAttached(false); }
            });
            setMode(devMode, false);
            render();
        }

        private void buildSelector(FrameLayout group, View indicator, TextView[] labels, String[] titles,
                java.util.function.IntConsumer selected, boolean segmented) {
            group.setBackground(ui.background(segmented ? CHAT_SURFACE : CHAT_CANVAS, 10, segmented ? CHAT_LINE : 0));
            indicator.setBackground(ui.background(CHAT_ACCENT, segmented ? 8 : 2, 0));
            String[] glyphs = {"message", "folder", "terminal", "git"};
            group.addView(indicator, new FrameLayout.LayoutParams(0, 0));
            LinearLayout row = ui.row();
            for (int i = 0; i < titles.length; i++) {
                final int choice = i;
                TextView label = ui.title(titles[i], segmented ? 13 : 11);
                label.setGravity(Gravity.CENTER);
                if (!segmented) {
                    android.graphics.drawable.Drawable icon = ui.icon(glyphs[i], 17, CHAT_ACCENT).getDrawable();
                    icon.setBounds(0, 0, ui.dp(17), ui.dp(17));
                    label.setCompoundDrawables(null, icon, null, null);
                    label.setCompoundDrawablePadding(ui.dp(4));
                    label.setPadding(0, ui.dp(10), 0, ui.dp(7));
                }
                label.setOnClickListener(view -> {
                    view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                    selected.accept(choice);
                });
                ui.tactile(label);
                label.setFocusable(true);
                row.addView(label, new LinearLayout.LayoutParams(0, MATCH, 1));
                labels[i] = label;
            }
            group.addView(row, new FrameLayout.LayoutParams(MATCH, MATCH));
            group.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
                if (r - l != or - ol || b - t != ob - ot) {
                    moveIndicator(group, indicator, labels, segmented ? (devMode ? 1 : 0) : tab, segmented, false);
                }
            });
        }

        private void moveIndicator(FrameLayout group, View indicator, TextView[] labels, int index,
                boolean segmented, boolean animate) {
            for (int i = 0; i < labels.length; i++) {
                labels[i].setSelected(i == index);
                labels[i].setTextColor(i == index ? (segmented ? CHAT_CANVAS : CHAT_ACCENT) : MUTED);
                if (!segmented) {
                    android.graphics.drawable.Drawable icon = labels[i].getCompoundDrawables()[1];
                    icon.setAlpha(i == index ? 255 : 145);
                }
            }
            if (group.getWidth() <= 0) return;
            TextView selected = labels[index];
            int width = selected.getWidth();
            if (width == 0) return;
            int inset = ui.dp(3);
            int lineInset = Math.max(ui.dp(6), width / 5);
            FrameLayout.LayoutParams size = new FrameLayout.LayoutParams(
                    width - 2 * (segmented ? inset : lineInset),
                    segmented ? group.getHeight() - 2 * inset : ui.dp(2),
                    segmented ? Gravity.TOP | Gravity.LEFT : Gravity.BOTTOM | Gravity.LEFT);
            if (segmented) size.topMargin = inset;
            indicator.setLayoutParams(size);
            float offset = selected.getLeft() + (segmented ? inset : lineInset);
            indicator.animate().cancel();
            if (animate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                indicator.setScaleX(segmented ? 1.14f : 1.24f);
                indicator.animate().translationX(offset).scaleX(1f).setDuration(segmented ? 340 : 280)
                        .setInterpolator(segmented ? OrbitAssistantViewVisual.SPRING_BOUNCY
                                : OrbitAssistantViewVisual.SPRING_SNAPPY).start();
            } else { indicator.setTranslationX(offset); indicator.setScaleX(1f); }
        }

        private void selectMode(int index) {
            if (devMode != (index == 1)) setMode(index == 1, true);
        }

        void setMode(boolean development, boolean animate) {
            boolean changed = devMode != development;
            if (animate && changed) ui.expand(frame);
            devMode = development;
            if (changed) {
                editingMessage = null;
                rulesSession = "";
                switchChat("", prefs.getString(modePreference(), ""));
                if (activeSession.isEmpty()) resumeLatestSession(development);
            }
            devActions.setVisibility(development ? View.VISIBLE : View.GONE);
            tabs.setVisibility(development ? View.VISIBLE : View.GONE);
            moveIndicator(modeToggle, modeSelection, modes, development ? 1 : 0, true, animate);
            updatePlan();
            setTab(tab, false);
            if (animate && changed && development) {
                ui.reveal(devActions, -8, 0);
                ui.reveal(tabs, -8, 0);
            }
        }

        void setTab(int selected, boolean animate) {
            int previous = tab;
            tab = selected;
            boolean showDev = devMode && selected > 0;
            conversation.setVisibility(showDev ? View.GONE : View.VISIBLE);
            dev.surface.setVisibility(showDev ? View.VISIBLE : View.GONE);
            if (!showDev) dev.hide();
            else dev.open(selected, animate ? Integer.signum(selected - previous) : 0);
            if (!showDev && animate && previous != selected && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                conversation.animate().cancel();
                conversation.setAlpha(.35f);
                conversation.setScaleX(.982f);
                conversation.setScaleY(.982f);
                conversation.setTranslationX(ui.dp(22 * Integer.signum(selected - previous)));
                conversation.animate().translationX(0f).alpha(1f).scaleX(1f).scaleY(1f).setDuration(320)
                        .setInterpolator(OrbitAssistantViewVisual.SPRING_SNAPPY).start();
            }
            moveIndicator(tabs, tabSelection, tabLabels, selected, false, animate);
        }

        private void runProject() { dev.runMenu(); }

        private void askFile(String name, String question, String content, long size) {
            if (sending || loadingChat || focusChanging) {
                toast(localized(R.string.wait_for_the_current_response));
                return;
            }
            JSONObject file = json("name", name, "size", size, "content", content);
            String input = question.trim();
            if (!input.isEmpty()) {
                setTab(0, true);
                send(input, java.util.Collections.emptyList(), java.util.Collections.singletonList(file), null);
                return;
            }
            if (fileAttachments().size() >= 4) {
                toast(localized(R.string.attach_up_to_four_files));
                return;
            }
            fileAttachments().add(file);
            setTab(0, true);
            rebuildAttachments(null);
            updateComposer();
            focusDraft();
        }

        private void newConversation() {
            if (!devMode) {
                switchChat("", "");
                return;
            }
            if (focusChanging || loadingChat) return;
            if (focusWorkspace.isEmpty() && projectWorkspace.isEmpty()) {
                recentFolders();
                return;
            }
            long generation = chatGeneration;
            String workspace = projectWorkspace;
            String path = projectPath;
            focusChanging = true;
            updateComposer();
            JSONObject input = activeSession.isEmpty() ? json("project_id", chatProject) : json("session_id", activeSession);
            request("chat.new", input, result -> {
                if (generation != chatGeneration || !devMode) return;
                JSONObject session = object(result, "session");
                String project = session.isNull("project_id") ? "" : session.optString("project_id");
                switchChat(project, session.optString("id"));
                projectWorkspace = workspace;
                projectPath = path;
                rememberFolder(session);
                if (currentChat != null) {
                    currentChat.updateFolder();
                    currentChat.setTab(0, true);
                }
            }, error -> {
                if (generation != chatGeneration) return;
                focusChanging = false;
                if (currentChat != null) currentChat.updateComposer();
                toast(error);
            });
        }

        private void recentFolders() {
            folderPicker("");
        }

        private ArrayList<String> recentPaths() {
            ArrayList<String> paths = new ArrayList<>();
            try {
                JSONArray recent = new JSONArray(prefs.getString("devRecent", "[]"));
                for (int i = 0; i < recent.length(); i++) paths.add(recent.getString(i));
            } catch (JSONException ignored) { }
            return paths;
        }

        private void togglePlan() {
            if (!devMode || sending) return;
            boolean next = !prefs.getBoolean("planMode", false);
            prefs.edit().putBoolean("planMode", next).apply();
            updatePlan();
        }

        private void setTeamMode(boolean enabled) {
            prefs.edit().putBoolean("devTeamMode", enabled).apply();
            updateComposer();
        }

        private void updatePlan() {
            updatePlanBanner();
        }

        private void updatePlanBanner() {
            String phase = chatProgress == null ? "" : chatProgress.optString("state");
            boolean working = sending && !cancelRequested && chatProgress != null
                    && chatProgress.optBoolean("plan_mode", false)
                    && !phase.equals("waiting_for_approval") && !phase.equals("unknown")
                    && !phase.equals("paused_quota");
            boolean visible = devMode && (working || (!sending && prefs.getBoolean("planMode", false)));
            boolean wasVisible = planBanner.getVisibility() == View.VISIBLE;
            planBannerText.setText(localized(working ? R.string.plan_preparing : R.string.plan_mode));
            planSpinner.setVisibility(working && android.animation.ValueAnimator.areAnimatorsEnabled()
                    ? View.VISIBLE : View.GONE);
            planBanner.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible && !wasVisible) ui.reveal(planBanner, 6, 0);
            if (!visible && wasVisible) {
                planBanner.animate().cancel();
                planBanner.setAlpha(1f);
                planBanner.setTranslationY(0f);
            }
        }

        private void updateThinking() {
            String state = chatProgress == null ? "" : chatProgress.optString("state");
            boolean searching = !cancelRequested && chatProgress != null && chatProgress.optBoolean("searching");
            boolean generatingImage = !cancelRequested && chatProgress != null && chatProgress.optBoolean("generating_image");
            JSONObject approval = currentApproval();
            boolean browsing = approval != null && "native_browser".equals(approval.optString("type"));
            boolean visible = sending && (cancelRequested || browsing || (!state.equals("waiting_for_approval")
                    && !state.equals("unknown") && (searching || generatingImage || pendingResponse == null || pendingResponse.text.isEmpty())));
            boolean wasVisible = thinking.getVisibility() == View.VISIBLE;
            thinking.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (!visible) return;
            if (!wasVisible) ui.reveal(thinking, 6, 0);
            thinkingDots.setVisibility(sending && !cancelRequested ? View.VISIBLE : View.GONE);
            thinkingLabel.setText(cancelRequested ? localized(R.string.ui_stopping)
                    : browsing ? localized("search".equals(approval.optString("action"))
                            ? R.string.searching_the_web_3 : R.string.browser_checking_page)
                    : generatingImage ? localized(R.string.generating_image)
                    : searching ? localized(R.string.searching_the_web_3)
                    : executionEvents.isEmpty() ? localized(R.string.thinking)
                    : executionLabel(executionEvents.get(executionEvents.size() - 1)));
            if (searching || generatingImage) {
                if (thinkingIcon.getVisibility() != View.VISIBLE) {
                    thinkingIcon.setVisibility(View.VISIBLE);
                    if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        thinkingIcon.setRotation(-30);
                        thinkingIcon.animate().rotation(0).setDuration(320)
                                .setInterpolator(OrbitAssistantViewVisual.SPRING).start();
                    }
                }
            } else thinkingIcon.setVisibility(View.GONE);
            JSONArray queries = chatProgress == null ? null : chatProgress.optJSONArray("web_queries");
            StringBuilder terms = new StringBuilder();
            for (int i = 0; searching && queries != null && i < queries.length(); i++) {
                if (terms.length() > 0) terms.append(" · ");
                terms.append(queries.optString(i));
            }
            thinkingQuery.setText(terms.toString());
        }

        private void chooseModelFor(String scope) {
            host.chooseModel(scope, (chatLabel, devLabel) -> {
                if (currentChat == this) {
                    updateChatModel(chatLabel);
                    updateDevModel(devLabel);
                    refreshUsage();
                }
            });
        }

        void updateContextUsage() {
            dev.setUsage(sessionUsage);
        }

        private void openContextSheet() {
            String activeModel = devMode ? devModelLabel : chatModelLabel;
            OrbitContextSheet.show(
                    ui,
                    OrbitAssistantView.this::request,
                    activeSession,
                    devMode ? "dev" : "chat",
                    activeModel,
                    sessionUsage,
                    sending,
                    updated -> {
                        sessionUsage = updated;
                        updateContextUsage();
                    },
                    compacted -> {
                        if (!activeSession.isEmpty()) readHistory(true);
                    },
                    OrbitAssistantView.this::toast
            );
        }

        private String formatModelChip(String label) {
            if (label == null || label.isEmpty()) return localized(R.string.model);
            return label + "  ⌄";
        }

        private void updateChatModel(String label) {
            chatModelLabel = label == null ? "" : label;
        }

        private void updateDevModel(String label) {
            devModelLabel = label == null ? "" : label;
            dev.setModelLabel(formatModelChip(label));
        }

        private void updateFolder() {
            String path = focusPath.isEmpty() ? projectPath : focusPath;
            String workspace = focusWorkspace.isEmpty() ? projectWorkspace : focusWorkspace;
            if (devMode && !activeSession.isEmpty() && !activeSession.equals(rulesSession)) {
                rulesSession = activeSession;
                rulesActive = false;
                String id = activeSession;
                request("chat.project.rules", json("session_id", id), result -> {
                    if (devMode && id.equals(activeSession)) {
                        rulesActive = result.optBoolean("active");
                        updateFolder();
                    }
                }, error -> { });
            }
            String caption = path.isEmpty() ? (workspace.isEmpty() ? localized(R.string.folder_2) : workspace) : "~/" + path;
            folderButton.setText(rulesActive && devMode ? localized(R.string.active_orbita_md) + caption + "  ⌄" : caption + "  ⌄");
            folderButton.setContentDescription(path.isEmpty() ? localized(R.string.choose_conversation_folder) : localized(R.string.conversation_folder) + path);
            if (devMode) {
                dev.scope(workspace, focusWorkspace.isEmpty() ? projectPath : "");
                if (tab > 0) setTab(tab, false);
            }
        }

        private void folderPicker(String initial) {
            if (sending || loadingChat || focusChanging) {
                toast(localized(R.string.wait_for_the_response_to_change_folders));
                return;
            }
            long generation = chatGeneration;
            OrbitFolderPicker.show(ui, OrbitAssistantView.this::request, recentPaths(), initial,
                    (sheet, path) -> selectFolder(sheet, path, generation), OrbitAssistantView.this::toast);
        }

        private void selectFolder(OrbitAssistantSheet sheet, String path, long generation) {
            if (focusChanging || generation != chatGeneration || !devMode) return;
            focusChanging = true;
            updateComposer();
            request("chat.folder.open", json("path", path), result -> {
                if (generation != chatGeneration) { sheet.dismiss(); return; }
                focusChanging = false;
                JSONObject session = object(result, "session");
                String project = session.isNull("project_id") ? "" : session.optString("project_id");
                String identity = session.optString("id");
                if (activeSession.isEmpty() && focusWorkspace.isEmpty() && projectWorkspace.isEmpty()) {
                    moveUnboundAttachments(identity);
                }
                if (!activeSession.equals(identity)) switchChat(project, identity);
                rememberFolder(session);
                ArrayList<String> paths = recentPaths();
                paths.remove(focusPath);
                paths.add(0, focusPath);
                prefs.edit().putString("devRecent", new JSONArray(paths.subList(0, Math.min(8, paths.size()))).toString()).apply();
                sheet.dismiss();
                updateFolder();
                updateComposer();
            }, error -> {
                if (generation != chatGeneration) return;
                focusChanging = false;
                updateComposer();
                toast(error);
            });
        }

        private void addChatIdentity(JSONObject input) {
            if (!activeSession.isEmpty()) put(input, "session_id", activeSession);
            if (!chatProject.isEmpty()) put(input, "project_id", chatProject);
        }

        View plus() {
            ImageView plus = ui.icon("plus", 17, TEXT);
            plus.setContentDescription(localized(R.string.add_to_conversation));
            ui.clickable(plus, 0, 16, 0, () -> {
                ui.spinNudge(plus, 54f);
                ArrayList<String> labels = new ArrayList<>();
                ArrayList<String> icons = new ArrayList<>();
                ArrayList<Runnable> actions = new ArrayList<>();
                menuItem(labels, icons, actions, localized(R.string.ui_gallery), "image", () -> images.gallery(imageCallback()));
                menuItem(labels, icons, actions, localized(R.string.camera), "camera", () -> images.camera(imageCallback()));
                menuItem(labels, icons, actions, localized(R.string.paste_image), "clipboard", () -> images.paste(imageCallback()));
                menuItem(labels, icons, actions, localized(R.string.attach_file), "file", this::pickDocuments);
                menuItem(labels, icons, actions, localized(R.string.new_conversation), "edit", this::newConversation);
                menuItem(labels, icons, actions, localized(R.string.previous_conversations), "clock", OrbitAssistantView.this::sessionList);
                if (devMode) {
                    menuItem(labels, icons, actions, localized(R.string.project_folder), "folder", this::recentFolders);
                    menuItem(labels, icons, actions, localized(R.string.run_project), "play", this::runProject);
                }
                ui.choose(localized(R.string.add_to_conversation), labels.toArray(new String[0]), icons.toArray(new String[0]),
                        index -> actions.get(index).run());
            });
            ui.tactile(plus);
            return plus;
        }

        private void pickDocuments() {
            long generation = chatGeneration;
            String selected = currentDraftKey;
            documents.pick(4 - fileAttachments().size(), file -> {
                String target = generation == chatGeneration ? currentDraftKey : selected;
                ArrayList<JSONObject> files = fileDrafts.computeIfAbsent(target, key -> new ArrayList<>());
                if (files.size() >= 4) {
                    toast(localized(R.string.attach_up_to_four_files));
                    return;
                }
                files.add(file);
                if (currentChat != null && target.equals(currentDraftKey)) {
                    currentChat.rebuildAttachments(null);
                    currentChat.updateComposer();
                }
            });
        }

        private ArrayList<JSONObject> fileAttachments() {
            return fileDrafts.computeIfAbsent(currentDraftKey, key -> new ArrayList<>());
        }

        private ArrayList<OrbitAssistantImages.Item> attachments() {
            return attachmentDrafts.computeIfAbsent(currentDraftKey, key -> new ArrayList<>());
        }

        Consumer<OrbitAssistantImages.Item> imageCallback() {
            long generation = chatGeneration;
            String selected = currentDraftKey;
            return item -> {
                if (activity.isDestroyed()) return;
                // Selecting the first Dev folder can replace an empty draft while encoding a preview.
                String target = generation == chatGeneration ? currentDraftKey : selected;
                ArrayList<OrbitAssistantImages.Item> list = attachmentDrafts.computeIfAbsent(target, key -> new ArrayList<>());
                if (list.size() >= 4) { toast(localized(R.string.attach_up_to_four_images)); return; }
                list.add(item);
                if (currentChat != null && target.equals(currentDraftKey)) {
                    currentChat.rebuildAttachments(item);
                    currentChat.updateComposer();
                }
            };
        }

        private View fileChip(JSONObject file, Runnable remove) {
            LinearLayout chip = ui.row();
            chip.setBackground(ui.background(SURFACE, 11, BORDER));
            ui.padding(chip, 7, 0);
            String name = file.optString("name");
            String size = android.text.format.Formatter.formatShortFileSize(activity, file.optLong("size"));
            ui.add(chip, ui.icon("file", 14, MUTED), 22, 38);
            TextView label = ui.text(name, 12, TEXT);
            ui.single(label);
            label.setMaxWidth(ui.dp(132));
            ui.add(chip, label, WRAP, WRAP);
            ui.gap(chip, 6);
            ui.add(chip, ui.text(size, 10, MUTED), WRAP, WRAP);
            if (remove != null) ui.add(chip, ui.iconButton("close", localized(R.string.remove) + name, 12, remove), 28, 38);
            return chip;
        }

        private void rebuildAttachments(OrbitAssistantImages.Item arriving) {
            attachmentRow.removeAllViews();
            java.util.List<OrbitAssistantImages.Item> items = attachments();
            ArrayList<JSONObject> files = fileAttachments();
            attachmentStrip.setVisibility(items.isEmpty() && files.isEmpty() ? View.GONE : View.VISIBLE);
            for (JSONObject file : files) {
                if (attachmentRow.getChildCount() > 0) ui.gap(attachmentRow, 6);
                ui.add(attachmentRow, fileChip(file, () -> {
                    files.remove(file);
                    rebuildAttachments(null);
                    updateComposer();
                }), WRAP, 38);
            }
            for (OrbitAssistantImages.Item item : items) {
                FrameLayout card = new FrameLayout(activity);
                card.setBackground(ui.background(SURFACE, 11, BORDER));
                card.setClipToOutline(true);
                ImageView photo = new ImageView(activity);
                photo.setContentDescription(localized(R.string.preview_of_attached_image));
                photo.setImageBitmap(item.thumbnail);
                photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
                photo.setOnClickListener(view -> images.load(item, image -> images.show(view, image)));
                card.addView(photo, new FrameLayout.LayoutParams(MATCH, MATCH));
                ImageView clear = ui.icon("close", 12, TEXT);
                clear.setContentDescription(localized(R.string.remove_image));
                ui.materialAction(clear, 24, () -> {
                    items.remove(item);
                    ui.expand(attachmentRow);
                    rebuildAttachments(null);
                    updateComposer();
                });
                FrameLayout.LayoutParams clearLayout = new FrameLayout.LayoutParams(ui.dp(25), ui.dp(25), Gravity.END | Gravity.TOP);
                clearLayout.setMargins(2, 3, 3, 0);
                card.addView(clear, clearLayout);
                if (attachmentRow.getChildCount() > 0) ui.gap(attachmentRow, 6);
                ui.add(attachmentRow, card, 68, 64);
                if (arriving == item && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    card.setAlpha(0); card.setScaleX(.85f); card.setScaleY(.85f);
                    card.animate().alpha(1).scaleX(1).scaleY(1).setDuration(230)
                            .setInterpolator(OrbitAssistantViewVisual.SPRING).start();
                }
            }
        }

        void menu() {
            LinearLayout body = ui.column();
            OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle("Órbita")
                    .setConversationSubtitle(localized(R.string.manage_this_conversation)).setView(body).create();
            LinearLayout search = ui.row();
            ui.padding(search, 12, 0);
            ui.add(search, ui.icon("search", 19, MUTED), 22, 24);
            ui.gap(search, 10);
            ui.flex(search, ui.text(localized(R.string.search_this_conversation) + "…", 14, MUTED));
            TextView shortcut = ui.text("Ctrl  F", 10, MUTED);
            ui.padding(shortcut, 6, 2);
            shortcut.setBackground(ui.background(ITEM, 6, 0));
            ui.add(search, shortcut, WRAP, WRAP);
            Runnable find = () -> { sheet.dismiss(); searchScope(); };
            ui.clickable(search, CHAT_SURFACE, 14, CHAT_LINE, find);
            ui.tactile(search);
            sheet.setOnKeyListener((dialog, key, event) -> {
                if (key != android.view.KeyEvent.KEYCODE_F || !event.isCtrlPressed()) return false;
                if (event.getAction() == android.view.KeyEvent.ACTION_UP) find.run();
                return true;
            });
            ui.add(body, search, MATCH, 40);
            ui.gap(body, 14);
            conversationMenuRow(body, sheet, "message", R.string.previous_conversations, "", OrbitAssistantView.this::sessionList);
            conversationMenuRow(body, sheet, "edit", R.string.new_conversation, "", this::newConversation);
            conversationMenuDivider(body);

            conversationMenuRow(body, sheet, "ai", devMode ? R.string.conversation_dev_model : R.string.conversation_chat_model,
                    devMode ? devModelLabel : chatModelLabel, () -> chooseModelFor(devMode ? "dev" : "chat"));
            conversationMenuRow(body, sheet, "plan", R.string.context_and_token_consumption, "", this::openContextSheet);
            LinearLayout web = ui.row();
            TextView webStatus = ui.text("", 12, MUTED);
            conversationMenuLabel(web, "browser", R.string.conversation_web_search, webStatus);
            android.widget.Switch webToggle = new android.widget.Switch(activity);
            webToggle.setContentDescription(localized(R.string.conversation_web_search));
            webToggle.setThumbTintList(android.content.res.ColorStateList.valueOf(CHAT_ACCENT));
            webToggle.setTrackTintList(new android.content.res.ColorStateList(
                    new int[][]{ {android.R.attr.state_checked}, {} }, new int[]{0xff66666c, 0xff333338}));
            webToggle.setChecked(prefs.getBoolean("webSearch", false));
            webStatus.setText(localized(webToggle.isChecked() ? R.string.conversation_enabled : R.string.conversation_disabled));
            webToggle.setOnCheckedChangeListener((button, checked) -> {
                prefs.edit().putBoolean("webSearch", checked).apply();
                webStatus.setText(localized(checked ? R.string.conversation_enabled : R.string.conversation_disabled));
            });
            ui.clickable(web, 0, 10, 0, () -> webToggle.setChecked(!webToggle.isChecked()));
            ui.add(web, webToggle, WRAP, 44);
            ui.gap(web, 5);
            ui.add(body, web, MATCH, 47);
            if (devMode) {
                if (!sending) conversationMenuRow(body, sheet, "plan", prefs.getBoolean("planMode", false)
                        ? R.string.plan_enabled : R.string.plan_disabled, "", this::togglePlan);
                conversationMenuRow(body, sheet, "contacts", prefs.getBoolean("devTeamMode", false)
                        ? R.string.team_mode_on : R.string.team_mode_off, "",
                        () -> setTeamMode(!prefs.getBoolean("devTeamMode", false)));
            }
            conversationMenuDivider(body);
            if (browser().hasSession(activeSession))
                conversationMenuRow(body, sheet, "device", R.string.open_agent_browser, "", () -> browser().show(activeSession));
            conversationMenuRow(body, sheet, "cookie", R.string.agent_browser_cookies, "", () -> browser().showCookieSettings());
            conversationMenuRow(body, sheet, "star", R.string.saved_messages, "", this::savedMessages);
            conversationMenuRow(body, sheet, "copy", R.string.copy_conversation, "", () -> exportChat(false));
            conversationMenuRow(body, sheet, "share", R.string.share_conversation, "", () -> exportChat(true));
            if (host.voicePlaying()) conversationMenuRow(body, sheet, "stop", R.string.stop_audio, "", host::stopVoice);
            conversationMenuDivider(body);
            conversationMenuRow(body, sheet, "text", R.string.appearance, "", this::readingSettings);
            conversationMenuRow(body, sheet, "contacts", R.string.account_and_model, "", () -> host.navigate("accounts"));
            conversationMenuRow(body, sheet, "folder", R.string.projects, "", () -> host.navigate("projects"));
            conversationMenuRow(body, sheet, "settings", R.string.settings, "", () -> host.navigate("assistant.settings"));
            if (devMode) {
                conversationMenuDivider(body);
                conversationMenuRow(body, sheet, "folder", R.string.project_folder, "", this::recentFolders);
                conversationMenuRow(body, sheet, "play", R.string.run_project, "", this::runProject);
                conversationMenuRow(body, sheet, "contacts", R.string.team_hub, "", this::showTeamHub);
                conversationMenuRow(body, sheet, "code", R.string.mcp_catalog, "",
                        () -> new OrbitMcpCatalog(OrbitAssistantView.this, activeSession).show());
                conversationMenuRow(body, sheet, "clock", R.string.restore_points, "", OrbitAssistantView.this::showCheckpoints);
            }
            sheet.show();
        }

        private void conversationMenuDivider(LinearLayout body) {
            ui.gap(body, 7);
            ui.add(body, ui.line(), MATCH, 1);
            ui.gap(body, 7);
        }

        private void conversationMenuLabel(LinearLayout row, String glyph, int label, TextView subtitle) {
            ui.padding(row, 7, 0);
            View icon = ui.icon(glyph, 17, TEXT);
            icon.setBackground(ui.background(0xff232326, 9, 0));
            ui.add(row, icon, 31, 31);
            ui.gap(row, 15);
            LinearLayout labels = ui.column();
            ui.add(labels, ui.text(localized(label), 14, TEXT), MATCH, WRAP);
            if (subtitle != null) {
                ui.single(subtitle);
                ui.add(labels, subtitle, MATCH, WRAP);
            }
            ui.flex(row, labels);
        }

        private void conversationMenuRow(LinearLayout body, OrbitAssistantSheet sheet, String glyph,
                                         int label, String subtitle, Runnable action) {
            LinearLayout row = ui.row();
            conversationMenuLabel(row, glyph, label, subtitle.isEmpty() ? null : ui.text(subtitle, 12, MUTED));
            ui.add(row, ui.icon("next_chevron", 13, MUTED), 22, 24);
            ui.clickable(row, 0, 10, 0, () -> { sheet.dismiss(); action.run(); });
            ui.tactile(row);
            row.setMinimumHeight(ui.dp(subtitle.isEmpty() ? 38 : 48));
            ui.add(body, row, MATCH, WRAP);
        }

        private void menuItem(ArrayList<String> labels, ArrayList<String> icons, ArrayList<Runnable> actions,
                String label, String icon, Runnable action) {
            labels.add(label);
            icons.add(icon);
            actions.add(action);
        }

        private void searchScope() {
            ui.choose(localized(R.string.search_messages_from), new String[]{localized(R.string.ui_all), localized(R.string.you), "Órbita"},
                    selected -> searchMessages(selected));
        }

        private void searchMessages(int scope) {
            ui.ask(localized(R.string.search_the_conversation), localized(R.string.word_or_excerpt), lastSearch, false, query -> {
                lastSearch = query;
                ArrayList<Message> matches = new ArrayList<>();
                ArrayList<String> labels = new ArrayList<>();
                java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(query,
                        java.util.regex.Pattern.LITERAL | java.util.regex.Pattern.CASE_INSENSITIVE
                                | java.util.regex.Pattern.UNICODE_CASE);
                for (Message message : messages) {
                    if ((scope == 1 && !message.mine) || (scope == 2 && message.mine)) continue;
                    java.util.regex.Matcher match = pattern.matcher(message.text);
                    if (!match.find()) continue;
                    int start = Math.max(0, match.start() - 24);
                    int end = Math.min(message.text.length(), match.end() + 55);
                    String excerpt = message.text.substring(start, end).replace('\n', ' ');
                    labels.add((message.mine ? localized(R.string.you) : "Órbita") + " · " + ui.day(message.at) + "\n"
                            + (start > 0 ? "…" : "") + excerpt + (end < message.text.length() ? "…" : ""));
                    matches.add(message);
                }
                if (matches.isEmpty()) {
                    ui.detail(localized(R.string.search_the_conversation), localized(R.string.no_messages_found_for) + query + "”.");
                    return;
                }
                ui.choose(localized(R.string.search_results), labels.toArray(new String[0]), index -> jumpTo(matches.get(index)));
            });
        }

        private void jumpTo(Message message) {
            View row = messageRows.get(message);
            if (row == null) return;
            int position = Math.max(0, row.getTop() - ui.dp(16));
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                scroll.smoothScrollTo(0, position);
                ui.reveal(row, 4, 0);
            } else scroll.scrollTo(0, position);
        }

        private void readingSettings() {
            ui.choose(localized(R.string.chat_appearance), new String[]{localized(R.string.text_size),
                    prefs.getBoolean("chatTimestamps", true) ? localized(R.string.hide_schedules) : localized(R.string.view_schedules)}, index -> {
                if (index == 1) {
                    prefs.edit().putBoolean("chatTimestamps", !prefs.getBoolean("chatTimestamps", true)).apply();
                    render(nearEnd());
                } else {
                    ui.choose(localized(R.string.text_size), new String[]{localized(R.string.ui_compact), localized(R.string.action_default), localized(R.string.ui_expanded)}, size -> {
                        prefs.edit().putInt("chatTextSize", new int[]{13, 15, 18}[size]).apply();
                        render(nearEnd());
                    });
                }
            });
        }

        private void copyText(String label, String value) {
            android.content.ClipboardManager clipboard = activity.getSystemService(android.content.ClipboardManager.class);
            if (clipboard == null) return;
            if (value.length() > 240000) {
                toast(localized(R.string.the_text_is_too_big_copy_individual));
                return;
            }
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, value));
            if (android.os.Build.VERSION.SDK_INT < 33) toast(localized(R.string.ui_copied));
        }

        private void exportChat(boolean share) {
            StringBuilder transcript = new StringBuilder();
            for (Message message : messages) {
                if (message.text.isEmpty() || message == pendingResponse) continue;
                if (transcript.length() > 0) transcript.append("\n\n");
                transcript.append(message.mine ? localized(R.string.you) : "Órbita").append("\n").append(message.text);
            }
            if (transcript.length() == 0) {
                toast(localized(R.string.the_conversation_is_empty));
            } else if (share) {
                if (transcript.length() > 240000) {
                    toast(localized(R.string.the_conversation_is_too_big_share_a));
                    return;
                }
                android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_SEND)
                        .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, transcript.toString());
                try {
                    activity.startActivity(android.content.Intent.createChooser(intent, localized(R.string.share_conversation)));
                } catch (android.content.ActivityNotFoundException error) {
                    toast(localized(R.string.no_apps_available_to_share));
                }
            } else copyText(localized(R.string.chat_with_orbita), transcript.toString());
        }

        private java.util.Set<String> pinned() {
            return prefs.getStringSet("pins:" + draftKey(), java.util.Collections.emptySet());
        }

        private void savedMessages() {
            java.util.Set<String> keys = pinned();
            ArrayList<Message> items = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
            for (Message message : messages) {
                if (!keys.contains(message.id)) continue;
                items.add(message);
                String text = message.text.replace('\n', ' ');
                labels.add((message.mine ? localized(R.string.you) : "Órbita") + "\n"
                        + (text.length() > 125 ? text.substring(0, 125) + "…" : text));
            }
            if (items.isEmpty()) ui.detail(localized(R.string.saved_messages), localized(R.string.save_a_message_from_the_menu_next));
            else ui.choose(localized(R.string.saved_messages), labels.toArray(new String[0]), i -> jumpTo(items.get(i)));
        }

        private void messageMenu(Message message) {
            boolean saved = pinned().contains(message.id);
            ArrayList<String> labels = new ArrayList<>();
            ArrayList<String> icons = new ArrayList<>();
            ArrayList<Runnable> actions = new ArrayList<>();
            menuItem(labels, icons, actions, localized(R.string.copy_message), "copy", () -> copyText(localized(R.string.message_from_orbita), message.text));
            menuItem(labels, icons, actions, localized(R.string.ui_quote_in_draft), "message", () -> {
                if (draft.length() > 0) draft.append("\n\n");
                draft.append("> " + message.text.replace("\n", "\n> ") + "\n\n");
                focusDraft();
            });
            if (message.mine && !message.id.isEmpty())
                menuItem(labels, icons, actions, localized(R.string.edit_message), "edit", () -> editMessage(message));
            if (!message.mine) {
                menuItem(labels, icons, actions, localized(R.string.listen_to_answer), "speaker", () -> host.play(message.text));
                if (original(message) != null)
                    menuItem(labels, icons, actions, localized(R.string.regenerate_response), "regenerate", () -> regenerate(message, null));
            }
            if (!message.id.isEmpty()) menuItem(labels, icons, actions, saved ? localized(R.string.remove_from_saved) : localized(R.string.save_message), "star", () -> {
                java.util.Set<String> keys = new java.util.LinkedHashSet<>(pinned());
                if (saved) keys.remove(message.id);
                else keys.add(message.id);
                prefs.edit().putStringSet("pins:" + draftKey(), keys).apply();
                render(nearEnd());
            });
            ui.choose(localized(R.string.message), labels.toArray(new String[0]), icons.toArray(new String[0]), i -> actions.get(i).run());
        }

        private Message original(Message answer) {
            if (answer.id.length() <= 2) return null;
            String id = answer.id.substring(0, answer.id.length() - 2) + "-u";
            for (Message item : messages) if (item.mine && id.equals(item.id)) return item;
            return null;
        }

        private void editMessage(Message message) {
            if (sending || loadingChat || focusChanging) { toast(localized(R.string.wait_for_the_current_execution)); return; }
            editingMessage = message;
            draft.setText(message.text);
            updateComposer();
            focusDraft();
        }

        private void regenerate(Message reply, View icon) {
            Message anchor = original(reply);
            if (anchor == null || sending || loadingChat || focusChanging) return;
            if (icon != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                icon.setRotation(0);
                icon.animate().rotation(360).setDuration(340).setInterpolator(OrbitAssistantViewVisual.EASE_OUT).start();
            }
            confirmRewind(anchor, anchor.text, java.util.Collections.emptyList());
        }

        private void confirmRewind(Message anchor, String input, java.util.List<OrbitAssistantImages.Item> selected) {
            long generation = chatGeneration;
            String detail = devMode
                    ? localized(R.string.file_changes_recorded_in_this_and_subsequent)
                    : localized(R.string.subsequent_messages_will_be_removed_from_this);
            ui.confirm(localized(R.string.return_to_this_message), detail, localized(R.string.continue_action), () -> {
                if (generation != chatGeneration || !messages.contains(anchor) || sending) return;
                editingMessage = null;
                draft.setText("");
                if (!selected.isEmpty()) attachments().clear();
                rebuildAttachments(null);
                send(input, selected, takeDraftFiles(), anchor);
            });
        }

        private void animateDiscard(java.util.List<Message> discarded) {
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
            for (Message removed : discarded) {
                View row = messageRows.get(removed);
                if (row != null) row.animate().alpha(0).translationY(-ui.dp(8)).setDuration(160)
                        .setInterpolator(OrbitAssistantViewVisual.EASE_OUT).start();
            }
        }

        private void undo(Message message, View button, View icon) {
            if (sending || loadingChat || message.id.length() <= 2 || !message.canUndo) return;
            long generation = chatGeneration;
            ui.confirm(localized(R.string.undo_round), localized(R.string.restore_files_changed_this_round), localized(R.string.undo), () -> {
                if (generation != chatGeneration || sending) return;
                button.setEnabled(false);
                request("chat.round.undo", json("id", message.id.substring(0, message.id.length() - 2)), result -> {
                    if (generation != chatGeneration) return;
                    message.canUndo = false;
                    dev.refreshFilesAndGit();
                    button.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                    toast(localized(R.string.changes_reverted));
                    if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        icon.animate().rotation(-360).setDuration(240).withEndAction(() -> {
                            if (generation == chatGeneration) render(nearEnd());
                        }).start();
                    } else render(nearEnd());
                }, error -> { button.setEnabled(true); toast(error); });
            });
        }

        private void focusDraft() {
            draft.requestFocus();
            draft.setSelection(draft.length());
            android.view.inputmethod.InputMethodManager keyboard =
                    activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (keyboard != null) keyboard.showSoftInput(draft, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        }

        private void buildExecution() {
            ui.padding(execution, 9, 2);
            execution.setBackground(ui.background(CHAT_SURFACE, 12, 0));
            LinearLayout header = ui.row();
            ui.add(header, executionDot, 6, 6);
            ui.gap(header, 6);
            ui.flex(header, executionHeadline);
            ui.add(header, executionChevron, 25, 24);
            ui.clickable(header, 0, 8, 0, () -> {
                boolean follow = nearEnd();
                ui.expand(execution);
                executionExpanded = !executionExpanded;
                if (executionExpanded) expandedActivity.add(activeSession);
                else expandedActivity.remove(activeSession);
                drawExecution();
                if (follow) scrollToEnd();
            });
            ui.add(execution, header, MATCH, 28);
            ui.padding(todoBox, 10, 8);
            todoBox.setBackground(ui.background(ITEM, 10, BORDER));
            todoBox.setVisibility(View.GONE);
            ui.add(execution, todoBox, MATCH, WRAP);
            ui.add(execution, monitorCards, MATCH, WRAP);
            subagentButton.setGravity(Gravity.CENTER_VERTICAL);
            subagentButton.setTextColor(MUTED);
            ui.padding(subagentButton, 8, 0);
            ui.clickable(subagentButton, 0, 8, 0, this::showSubagents);
            ui.add(execution, subagentButton, MATCH, 40);
            ui.add(execution, wakeupButton, MATCH, WRAP);
            executionViewport.addView(executionLog);
            ui.add(execution, executionViewport, MATCH, 220);
        }

        private void drawTodoBox() {
            if (renderedTodos == currentTodos) return;
            renderedTodos = currentTodos;
            todoBox.removeAllViews();
            int total = currentTodos == null ? 0 : currentTodos.length();
            if (total == 0) {
                todoBox.setVisibility(View.GONE);
                return;
            }
            todoBox.setVisibility(View.VISIBLE);
            int done = 0;
            for (int i = 0; i < total; i++) {
                JSONObject item = currentTodos.optJSONObject(i);
                if (item != null && "completed".equals(item.optString("status"))) done++;
            }
            TextView cap = ui.title(localized(R.string.execution_plan) + done + "/" + total, 11);
            cap.setTextColor(MUTED);
            ui.add(todoBox, cap, MATCH, WRAP);
            ui.gap(todoBox, 5);
            for (int i = 0; i < total; i++) {
                JSONObject item = currentTodos.optJSONObject(i);
                if (item == null) continue;
                String status = item.optString("status");
                String label = "in_progress".equals(status) && !item.optString("activeForm").trim().isEmpty()
                        ? item.optString("activeForm").trim()
                        : item.optString("content").trim();
                LinearLayout row = ui.row();
                row.setGravity(Gravity.TOP);
                TextView mark = ui.text(
                        "completed".equals(status) ? "✓" : ("in_progress".equals(status) ? "●" : "○"),
                        11,
                        "completed".equals(status) ? MUTED : ("in_progress".equals(status) ? TEXT : FAINT)
                );
                TextView text = "in_progress".equals(status) ? ui.title(label, 12) : ui.text(label, 12, "completed".equals(status) ? MUTED : BODY);
                text.setLineSpacing(ui.dp(2), 1f);
                ui.add(row, mark, 16, WRAP);
                ui.flex(row, text);
                ui.add(todoBox, row, MATCH, WRAP);
                if (i < total - 1) ui.gap(todoBox, 4);
            }
        }

        void drawExecution() {
            boolean show = devMode ? (sending || !executionEvents.isEmpty() || executionTeam.has("name") || subagents.length() > 0 || (currentTodos != null && currentTodos.length() > 0)) : hasChatToolActivity();
            boolean wasVisible = execution.getVisibility() == View.VISIBLE;
            execution.setVisibility(show ? View.VISIBLE : View.GONE);
            if (!show) return;
            if (!wasVisible) ui.reveal(execution, 6, 0);
            drawTodoBox();
            drawMonitorCards();
            todoBox.setVisibility(executionExpanded && currentTodos != null && currentTodos.length() > 0 ? View.VISIBLE : View.GONE);
            monitorCards.setVisibility(executionExpanded ? View.VISIBLE : View.GONE);
            String state = chatProgress == null ? "" : chatProgress.optString("state");
            boolean paused = state.equals("paused_quota");
            boolean waiting = paused || state.equals("waiting_for_approval") || state.equals("unknown");
            double wakeAt = chatProgress == null ? 0 : chatProgress.optDouble("wake_at", 0);
            executionDot.setVisibility(sending && !waiting && wakeAt == 0 ? View.VISIBLE : View.GONE);
            wakeupButton.setVisibility(sending && wakeAt > 0 ? View.VISIBLE : View.GONE);
            if (wakeAt > 0) wakeupButton.setText(wakeLabel(wakeAt));
            JSONObject latest = executionEvents.isEmpty() ? null : executionEvents.get(executionEvents.size() - 1);
            String result;
            if (sending && cancelRequested) result = localized(R.string.ui_stopping);
            else if (sending && wakeAt > 0) result = localized(R.string.mvp_title_wakeup);
            else if (sending && paused) result = localized(R.string.paused_by_quota);
            else if (sending && chatProgress != null && chatProgress.optBoolean("monitor_waiting")) {
                result = localized(R.string.monitor_waiting);
            } else if (sending) result = waiting ? localized(R.string.awaiting_decision) : latest == null ? localized(R.string.in_progress) : executionLabel(latest);
            else if (chatCancelled) result = localized(R.string.interrupted);
            else result = chatError.isEmpty() ? localized(R.string.completed_2) : localized(R.string.ui_ended);
            int count = 0;
            for (JSONObject event : executionEvents) if (event.optString("type").startsWith("tool.")) count++;
            ui.single(executionHeadline);
            executionHeadline.setText(result);
            executionChevron.setContentDescription(count > 0 ? count + (count == 1
                    ? localized(R.string.action) : localized(R.string.actions)) : localized(R.string.ui_activity));
            executionViewport.getLayoutParams().height = ui.dp(Math.min(220, Math.max(30, executionEvents.size() * 31)));
            executionViewport.setVisibility(executionExpanded ? View.VISIBLE : View.GONE);
            updateTeamSummary();
            float rotation = executionExpanded ? 180f : 0f;
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                executionChevron.animate().rotation(rotation).setDuration(200).start();
            } else executionChevron.setRotation(rotation);
            if (executionExpanded) {
                executionLog.removeAllViews();
                int start = 0;
                for (int i = start; i < executionEvents.size(); i++) {
                    JSONObject event = executionEvents.get(i);
                    TextView line = ui.text((executionStepCompleted(event) ? "✓ " : "· ") + executionLabel(event), 11, TEXT);
                    ui.single(line);
                    line.setGravity(Gravity.CENTER_VERTICAL);
                    JSONObject tool = toolDetail(event);
                    String checkpoint = tool == null ? "" : tool.optString("checkpoint_id");
                    if (!sending && tool != null && "NotebookEdit".equals(tool.optString("name")) && !checkpoint.isEmpty()) {
                        LinearLayout row = ui.row();
                        ui.flex(row, line);
                        ui.add(row, ui.pill(localized(R.string.notebook_restore), null, false,
                                () -> restoreCheckpoint(activeSession, checkpoint)), WRAP, 36);
                        ui.add(executionLog, row, MATCH, 38);
                        ui.reveal(row, 4, Math.min(i * 25, 200));
                    } else {
                        ui.add(executionLog, line, MATCH, 31);
                        ui.reveal(line, 4, Math.min(i * 25, 200));
                    }
                }
            }
        }

        private void drawMonitorCards() {
            if (monitorCards.getChildCount() > monitorLogs.size()) monitorCards.removeAllViews();
            int index = 0;
            for (OrbitMonitorLog log : monitorLogs.values()) {
                View card = log.card();
                if (card.getParent() != monitorCards) {
                    // A new execution can replace old rows while retaining the same number of monitors.
                    while (monitorCards.getChildCount() > index) monitorCards.removeViewAt(index);
                    if (card.getParent() instanceof ViewGroup) ((ViewGroup) card.getParent()).removeView(card);
                    LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(MATCH, WRAP);
                    layout.topMargin = ui.dp(5);
                    monitorCards.addView(card, layout);
                    ui.reveal(card, 5, 0);
                }
                String job = chatProgress == null ? "" : chatProgress.optString("id");
                log.control(sending && !cancelRequested, () -> request("chat.monitor.stop",
                        json("id", job, "monitor_id", log.id), result -> {}, error -> toast(error)));
                index++;
            }
        }

        private final Runnable teamClock = this::updateTeamSummary;

        private void updateTeamSummary() {
            subagentButton.removeCallbacks(teamClock);
            boolean team = executionTeam.has("name");
            subagentButton.setVisibility(team || subagents.length() > 0 ? View.VISIBLE : View.GONE);
            int activeAgents = 0;
            long started = 0;
            for (int i = 0; i < subagents.length(); i++) {
                JSONObject agent = subagents.optJSONObject(i);
                if (agent != null && OrbitSubagentSheet.isActive(agent)) {
                    activeAgents++;
                    if (started == 0 || agent.optLong("started_at") < started) started = agent.optLong("started_at");
                }
            }
            String label = team ? localized(R.string.team_completed_activity) : localized(R.string.ui_subagents_2) + subagents.length();
            if (activeAgents > 0) label += " · " + activity.getString(R.string.mvp_team_active, activeAgents);
            if (activeAgents > 0 && started > 0) {
                label += " · " + Math.max(0, System.currentTimeMillis() / 1000 - started) + " s";
                if (subagentButton.isShown()) subagentButton.postDelayed(teamClock, 1000);
            }
            ui.single(subagentButton);
            subagentButton.setText(label + "  ›");
        }

        private String wakeLabel(double wakeAt) {
            String time = android.text.format.DateFormat.getTimeFormat(activity)
                    .format(new java.util.Date((long) (wakeAt * 1000)));
            return activity.getString(R.string.mvp_wakeup, time);
        }

        private void showWakeup() {
            if (!sending || chatProgress == null) return;
            String id = chatProgress.optString("id");
            double wakeAt = chatProgress.optDouble("wake_at", 0);
            if (wakeAt <= 0 || id.isEmpty()) return;
            new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.mvp_title_wakeup))
                    .setMessage(wakeLabel(wakeAt))
                    .setPositiveButton(localized(R.string.mvp_resume_now), (dialog, which) ->
                            request("chat.wakeup.resume", json("id", id, "wake_at", wakeAt), this::acceptControl))
                    .setNegativeButton(localized(R.string.mvp_cancel_wakeup), (dialog, which) ->
                            ui.confirm(localized(R.string.mvp_cancel_wakeup), localized(R.string.mvp_cancel_wakeup_detail),
                                    localized(R.string.mvp_cancel_wakeup), () -> {
                                        if (id.equals(pendingChatId)) cancelResponse();
                                    }))
                    .show();
        }

        private void showTeamHub() {
            openLatestTeamSheet(true);
        }

        private void openLatestTeamSheet(boolean inviteIfMissing) {
            if (subagentSheet != null && subagentSheet.isShowing()) return;
            if (sending && executionTeam.has("name") && !executionTeam.optBoolean("closed")) {
                openTeamSheet(subagentJobId, subagents, executionTeam);
                return;
            }
            if (activeSession.isEmpty()) {
                if (inviteIfMissing) inviteTeam();
                return;
            }
            if (!devMode) {
                if (!inviteIfMissing && !subagentJobId.isEmpty() && (subagents.length() > 0 || executionTeam.has("name"))) {
                    openTeamSheet(subagentJobId, subagents, executionTeam);
                }
                return;
            }
            if (openingTeamSheet) return;
            openingTeamSheet = true;
            String session = activeSession;
            long generation = chatGeneration;
            request("chat.team", json("session_id", session), reply -> {
                openingTeamSheet = false;
                if (generation != chatGeneration || !session.equals(activeSession) || currentChat != this || !devMode) return;
                if (subagentSheet != null && subagentSheet.isShowing()) return;
                JSONObject team = reply.optJSONObject("team");
                if (team == null) {
                    if (inviteIfMissing) inviteTeam();
                    else if (!subagentJobId.isEmpty() && (subagents.length() > 0 || executionTeam.has("name"))) {
                        openTeamSheet(subagentJobId, subagents, executionTeam);
                    }
                    return;
                }
                String latestJob = reply.optString("id");
                JSONArray latestAgents = array(reply, "subagents");
                syncTeamState(latestJob, latestAgents, team);
                openTeamSheet(latestJob, latestAgents, team);
                String phase = reply.optString("state");
                if (phase.equals("running") || phase.equals("queued") || phase.equals("waiting_for_approval")
                        || phase.equals("paused_quota") || phase.equals("stopping")) subagentSheet.watch();
            }, error -> {
                openingTeamSheet = false;
                if (generation != chatGeneration || !session.equals(activeSession) || currentChat != this) return;
                if (!inviteIfMissing && !subagentJobId.isEmpty() && (subagents.length() > 0 || executionTeam.has("name"))) {
                    openTeamSheet(subagentJobId, subagents, executionTeam);
                } else if (inviteIfMissing) {
                    toast(error);
                }
            });
        }

        private void inviteTeam() {
            if (sending || loadingChat || focusChanging) {
                toast(localized(R.string.team_wait_for_run));
                return;
            }
            setTeamMode(true);
            toast(localized(R.string.team_turn_on_hint));
            draft.requestFocus();
        }

        private void offerTeamChoice() {
            if (!devMode || !shell.isShown() || subagentJobId.isEmpty() || !executionTeam.has("name")) return;
            String session = activeSession;
            new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.team_wrap_title))
                    .setMessage(localized(R.string.team_wrap_question))
                    .setNegativeButton(localized(R.string.team_close_title), (dialog, which) -> {
                        if (!session.equals(activeSession) || sending) return;
                        if (subagentSheet != null) subagentSheet.dismiss();
                        openTeamSheet(subagentJobId, subagents, executionTeam);
                        subagentSheet.closeTeam();
                    })
                    .setPositiveButton(localized(R.string.team_join_action), (dialog, which) -> {
                        if (!session.equals(activeSession) || sending) return;
                        setTeamMode(true);
                        if (subagentSheet != null) subagentSheet.dismiss();
                        showSubagents();
                    }).show();
        }

        private void showSubagents() {
            if (openTeamOnReply || sending) {
                if (subagentJobId.isEmpty() || (subagents.length() == 0 && !executionTeam.has("name"))) return;
                if (subagentSheet != null && subagentSheet.isShowing()) return;
                openTeamSheet(subagentJobId, subagents, executionTeam);
                return;
            }
            openLatestTeamSheet(false);
        }

        private void openDiscussionWhenReady(String job) {
            if (!openTeamOnReply || !devMode || !shell.isShown() || cancelRequested || subagents.length() == 0) return;
            JSONArray messages = array(executionTeam, "mailbox");
            for (int i = messages.length() - 1; i >= 0; i--) {
                JSONObject item = messages.optJSONObject(i);
                if (item == null || !job.equals(item.optString("job_id"))) continue;
                if (!item.optString("kind").equals("reply") && !item.optString("kind").equals("discussion")) continue;
                openTeamOnReply = false;
                showSubagents();
                return;
            }
        }

        private void openTeamSheet(String job, JSONArray agents, JSONObject team) {
            subagentSheet = new OrbitSubagentSheet(OrbitAssistantView.this, job, agents, team, latest -> {
                if (!job.equals(subagentJobId)) return;
                subagents = latest;
                drawExecution();
            }, value -> copyText(localized(R.string.subagent_result), value),
                    sending ? "" : activeSession,
                    prefs.getBoolean("planMode", false));
        }

        void updateStatus() {
            statusText.setText(status());
            statusText.setTextColor(chatDisconnected ? MUTED : statusColor());
        }

        void updateControl() {
            approvals.removeAllViews();
            updateBrowserDock();
            updateStatus();
            updatePlan();
            String phase = chatProgress == null ? "" : chatProgress.optString("state");
            JSONObject control = currentApproval();
            String controlType = control == null ? "" : control.optString("type");
            boolean planReview = "plan_approval".equals(controlType);
            boolean planQuestion = "clarification".equals(controlType);
            if (!planReview && !planQuestion && activePlanDialog != null) {
                activePlanDialog.dismiss();
                activePlanDialog = null;
            }
            if (sending && !cancelRequested && phase.equals("paused_quota")) {
                ui.add(approvals, ui.text(localized(R.string.quota_exhausted_execution_is_paused), 12, OrbitAssistantViewVisual.MUTED), MATCH, WRAP);
                TextView resume = ui.pill(localized(R.string.resume_execution), "play", true, () -> resumePaused(false));
                resume.setEnabled(!chatProgress.optString("pause_id").equals(requestedPause));
                ui.add(approvals, resume, WRAP, 36);
            } else if (sending && !cancelRequested && (phase.equals("waiting_for_approval") || phase.equals("unknown"))) {
                if (planReview || planQuestion) {
                    showPlanDecision(control, planReview);
                } else if ("native_browser".equals(controlType)) {
                    executeBrowserControl(control);
                } else if (control != null && teamRequest(control.optString("title"))) {
                    showTeamDecision(control);
                } else if (control != null && !control.optString("diff").isEmpty()) {
                    showInlineReview(control);
                } else {
                    TextView reviewBtn = ui.pill(phase.equals("unknown") ? localized(R.string.review_uncertain_execution) : localized(R.string.review_pending_decision),
                            "check", false, () -> presentApproval("chat", chatProgress, this::acceptControl));
                    ui.add(approvals, reviewBtn, WRAP, 36);
                    ui.popIn(reviewBtn, 0);
                }
            }
            JSONObject terminal = chatProgress == null ? null : chatProgress.optJSONObject("terminal");
            if (terminal == null) terminal = lastTerminal;
            if (terminal != null && !terminal.optString("id").isEmpty() && devMode) {
                JSONObject selected = terminal;
                ui.gap(approvals, 7);
                ui.add(approvals, ui.pill(localized(R.string.open_exit), "terminal", false,
                        () -> openTerminal(selected)), WRAP, 34);
            }
        }

        private void showAccountSwitch(String position) {
            int version = ++accountNoticeGeneration;
            accountNotice.setText(localized(R.string.account_switched_automatically_account) + position);
            accountNotice.setVisibility(View.VISIBLE);
            accountNotice.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            ui.reveal(accountNotice, -9, 0);
            accountNotice.postDelayed(() -> {
                if (version != accountNoticeGeneration) return;
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    accountNotice.animate().alpha(0).translationY(-ui.dp(7)).setDuration(180).withEndAction(() -> {
                        if (version == accountNoticeGeneration) accountNotice.setVisibility(View.GONE);
                    }).start();
                } else accountNotice.setVisibility(View.GONE);
            }, 2500);
        }

        private void updateBrowserDock() {
            String session = activeSession;
            browserDock.removeAllViews();
            if (!browser().hasSession(session)) {
                expandedBrowserSession = "";
                browserDock.setVisibility(View.GONE);
                return;
            }
            boolean expanded = session.equals(expandedBrowserSession);
            if (!expanded) expandedBrowserSession = "";
            browserDock.setVisibility(View.VISIBLE);
            browserDock.setBackground(ui.background(CHAT_SURFACE, 13, CHAT_LINE));

            LinearLayout heading = ui.row();
            ui.padding(heading, 4, 0);
            String host = browser().site(session);
            String label = localized(R.string.agent_browser);
            if (host != null && !host.isEmpty()) label += " · " + host;
            Runnable openBrowser = () -> {
                if (expanded) {
                    expandedBrowserSession = "";
                    updateBrowserDock();
                }
                browser().show(session);
            };
            TextView open = ui.pill(label, "device", false, openBrowser);
            open.setGravity(Gravity.CENTER_VERTICAL);
            open.setBackground(ui.ripple(Color.TRANSPARENT, 9, 0));
            heading.addView(open, new LinearLayout.LayoutParams(0, MATCH, 1));
            ui.add(heading, ui.iconButton(expanded ? "down" : "up",
                    localized(expanded ? R.string.agent_browser_hide_preview : R.string.agent_browser_show_preview),
                    16, () -> {
                        expandedBrowserSession = expanded ? "" : session;
                        ui.expand(conversation);
                        updateBrowserDock();
                        if (!expanded && browserDock.getChildCount() > 1)
                            ui.reveal(browserDock.getChildAt(1), 10, 0);
                    }), 44, MATCH);
            ui.add(browserDock, heading, MATCH, 44);
            if (!expanded) return;

            android.graphics.Bitmap snapshot = browser().preview(session);
            if (snapshot == null) {
                TextView placeholder = ui.text(localized(R.string.agent_browser_no_preview), 12, MUTED);
                ui.padding(placeholder, 12, 8);
                ui.add(browserDock, placeholder, MATCH, WRAP);
                return;
            }
            ImageView preview = new ImageView(activity);
            preview.setImageBitmap(snapshot);
            preview.setScaleType(ImageView.ScaleType.MATRIX);
            preview.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
                float scale = (r - l) / (float) snapshot.getWidth();
                android.graphics.Matrix matrix = new android.graphics.Matrix();
                matrix.setScale(scale, scale);
                preview.setImageMatrix(matrix);
            });
            preview.setBackground(ui.background(SURFACE, 8, 0));
            preview.setClipToOutline(true);
            preview.setContentDescription(localized(R.string.open_agent_browser));
            preview.setOnClickListener(view -> openBrowser.run());
            LinearLayout.LayoutParams previewLayout = new LinearLayout.LayoutParams(MATCH, ui.dp(120));
            previewLayout.setMargins(ui.dp(7), 0, ui.dp(7), ui.dp(7));
            browserDock.addView(preview, previewLayout);
        }

        private void executeBrowserControl(JSONObject control) {
            String job = chatProgress.optString("id");
            String requestId = control.optString("request_id");
            String key = job + "/" + requestId;
            if (key.equals(browserRequest)) {
                if (browserReport != null && !browserSubmitting) submitBrowserReport(job, requestId);
                return;
            }
            browserRequest = key;
            browserReport = null;
            browserSubmitting = false;
            browser().run(control.optString("session_id"), control.optString("action"),
                    control.optJSONObject("arguments"), report -> {
                if (!key.equals(browserRequest) || activity.isFinishing() || activity.isDestroyed()) return;
                browserReport = report;
                if (currentChat != null) currentChat.deliverBrowserReport(job, requestId);
            });
        }

        private void deliverBrowserReport(String job, String requestId) {
            JSONObject current = currentApproval();
            if (current != null && job.equals(chatProgress.optString("id"))
                    && requestId.equals(current.optString("request_id"))) submitBrowserReport(job, requestId);
        }

        private void submitBrowserReport(String job, String requestId) {
            browserSubmitting = true;
            String key = job + "/" + requestId;
            request("chat.approve", json("id", job, "request_id", requestId, "browser_report", browserReport),
                    result -> {
                        if (!browserRequest.equals(key)) return;
                        browserSubmitting = false;
                        JSONObject current = currentApproval();
                        if (currentChat == this && current != null && job.equals(chatProgress.optString("id"))
                                && requestId.equals(current.optString("request_id"))) acceptControl(result);
                    }, error -> {
                        if (!browserRequest.equals(key)) return;
                        browserSubmitting = false;
                        toast(error);
                    });
        }

        private void acceptControl(JSONObject result) {
            if (!sending || !pendingChatId.equals(result.optString("id", pendingChatId))) return;
            chatProgress = result;
            drawExecution();
            updateControl();
        }

        private void showTeamDecision(JSONObject control) {
            JSONObject coordination = coordinationOf(control);
            String tool = control.optString("title");
            LinearLayout row = ui.row();
            row.setBackground(ui.background(SURFACE, 10, BORDER));
            ui.padding(row, 11, 6);
            ui.add(row, ui.icon("contacts", 16, MUTED), 22, 24);
            ui.gap(row, 8);
            LinearLayout summary = ui.column();
            ui.add(summary, ui.title(localized(teamTitle(tool)), 13), MATCH, WRAP);
            String target = coordination.optString(tool.equals("SendMessage") ? "recipient" : "name");
            if (!target.isEmpty()) {
                TextView name = ui.text(OrbitSubagentSheet.displayName(target), 11, MUTED);
                ui.single(name);
                ui.add(summary, name, MATCH, WRAP);
            }
            ui.flex(row, summary);
            ui.gap(row, 8);
            ui.add(row, ui.icon("chevron", 14, MUTED), 22, 30);
            row.setContentDescription(localized(teamTitle(tool)) + " · " + localized(R.string.team_approval_review));
            ui.clickable(row, SURFACE, 10, BORDER,
                    () -> presentControl("chat", chatProgress.optString("id"), control, this::acceptControl));
            ui.add(approvals, row, MATCH, 52);
            ui.reveal(row, 6, 0);
        }

        private void showInlineReview(JSONObject control) {
            LinearLayout card = ui.boxed(10);
            ui.add(card, ui.title(localized(R.string.review_changes), 14), MATCH, 25);
            JSONArray steps = array(control, "steps");
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.optJSONObject(i);
                JSONObject args = step == null ? null : step.optJSONObject("payload");
                String path = args == null ? "" : args.optString("path");
                if (!path.isEmpty()) {
                    TextView file = ui.text(path, 12, MUTED);
                    file.setTypeface(Typeface.MONOSPACE);
                    ui.add(card, file, MATCH, WRAP);
                }
            }
            ui.gap(card, 6);
            Runnable review = () -> presentControl("chat", chatProgress.optString("id"), control, this::acceptControl);
            if (control.has("notebook_summary")) {
                ui.add(card, ui.pill(localized(R.string.notebook_cell), "code", false, review), WRAP, 40);
                ui.add(approvals, card, MATCH, WRAP);
                ui.reveal(card, 8, 0);
                return;
            }
            OrbitDiffView diff = new OrbitDiffView(ui, control.optString("diff"));
            ui.add(card, diff.summary(review), MATCH, WRAP);
            ui.gap(card, 8);
            LinearLayout buttons = ui.row();
            TextView reject = ui.pill(localized(R.string.ui_decline), null, false, () -> decideInline(control, false, buttons));
            TextView approve = ui.pill(localized(R.string.ui_approve), null, true, () -> decideInline(control, true, buttons));
            buttons.addView(reject, new LinearLayout.LayoutParams(0, ui.dp(35), 1));
            ui.gap(buttons, 8);
            buttons.addView(approve, new LinearLayout.LayoutParams(0, ui.dp(35), 1));
            ui.add(card, buttons, MATCH, WRAP);
            ui.add(approvals, card, MATCH, WRAP);
            ui.popIn(card, 0);
        }

        private JSONObject currentApproval() {
            if (!sending || cancelRequested || chatProgress == null) return null;
            String phase = chatProgress.optString("state");
            if (!phase.equals("waiting_for_approval") && !phase.equals("unknown")) return null;
            Object approval = chatProgress.opt("approval");
            if (approval instanceof JSONObject) return (JSONObject) approval;
            if (approval instanceof JSONArray && ((JSONArray) approval).length() == 1) {
                return ((JSONArray) approval).optJSONObject(0);
            }
            return null;
        }

        private void showPlanDecision(JSONObject control, boolean review) {
            String jobId = chatProgress.optString("id");
            String requestId = control.optString("request_id");
            String key = jobId + "/" + requestId;
            boolean submitting = key.equals(pendingPlanDecision);
            JSONArray questions = control.optJSONArray("questions");
            int count = questions == null ? 0 : questions.length();
            String title = review ? control.optString("title", localized(R.string.plan_default_title))
                    : count > 0 ? activity.getResources().getQuantityString(R.plurals.plan_question_count, count, count)
                    : localized(R.string.plan_questions);
            boolean fresh = !key.equals(activePlanRequestId);
            if (fresh && activePlanDialog != null) activePlanDialog.dismiss();
            View card = OrbitPlanSheet.decisionCard(ui, review ? "plan" : "message",
                    localized(submitting ? R.string.plan_sending
                            : review ? R.string.plan_needs_review : R.string.agent_question),
                    title, submitting ? null : localized(review ? R.string.plan_open : R.string.plan_respond),
                    () -> openPlanDecision(jobId, control, review));
            card.setEnabled(!submitting);
            ui.add(approvals, card, MATCH, WRAP);
            if (fresh) {
                activePlanRequestId = key;
                ui.reveal(card, 6, 0);
                openPlanDecision(jobId, control, review);
            }
        }

        private void openPlanDecision(String jobId, JSONObject control, boolean review) {
            if (activePlanDialog != null && activePlanDialog.isShowing()) return;
            if (review) {
                activePlanDialog = OrbitPlanSheet.showPlan(activity, ui, control,
                        () -> submitPlanDecision(jobId, control, "chat.approve", null),
                        feedback -> submitPlanDecision(jobId, control, "chat.reject", feedback));
            } else {
                activePlanDialog = OrbitPlanSheet.showQuestions(activity, ui, control,
                        answer -> submitPlanDecision(jobId, control, "chat.approve", answer));
            }
        }

        private void submitPlanDecision(String jobId, JSONObject control, String action, String answer) {
            JSONObject current = currentApproval();
            String requestId = control.optString("request_id");
            String key = jobId + "/" + requestId;
            if (current == null || !jobId.equals(chatProgress.optString("id"))
                    || !requestId.equals(current.optString("request_id")) || key.equals(pendingPlanDecision)) return;
            pendingPlanDecision = key;
            updateControl();
            JSONObject input = answer == null ? json("id", jobId, "request_id", requestId)
                    : json("id", jobId, "request_id", requestId, "answer", answer);
            long generation = chatGeneration;
            request(action, input, result -> {
                if (key.equals(pendingPlanDecision)) pendingPlanDecision = "";
                if (generation != chatGeneration || currentChat != this) return;
                JSONObject waiting = currentApproval();
                if (waiting != null && requestId.equals(waiting.optString("request_id"))) acceptControl(result);
            }, error -> {
                if (key.equals(pendingPlanDecision)) pendingPlanDecision = "";
                if (generation != chatGeneration || currentChat != this) return;
                updateControl();
                toast(error);
            });
        }

        private void decideInline(JSONObject control, boolean approve, LinearLayout buttons) {
            if (!sending || cancelRequested || chatProgress == null || !chatProgress.optString("state").equals("waiting_for_approval")) return;
            for (int i = 0; i < buttons.getChildCount(); i++) buttons.getChildAt(i).setEnabled(false);
            JSONObject input = json("id", chatProgress.optString("id"), "request_id", control.optString("request_id"));
            request(approve ? "chat.approve" : "chat.reject", input, this::acceptControl, error -> {
                for (int i = 0; i < buttons.getChildCount(); i++) buttons.getChildAt(i).setEnabled(true);
                toast(error);
            });
        }

        private void sendDraft() {
            String message = draft.getText().toString();
            String trimmed = message.trim();
            if ((trimmed.isEmpty() && attachments().isEmpty() && fileAttachments().isEmpty()) || sending || loadingChat || focusChanging) return;
            if (trimmed.codePointCount(0, trimmed.length()) > 40000) {
                draft.setError(localized(R.string.use_up_to_40_000_characters_per));
                return;
            }
            if (devMode && focusWorkspace.isEmpty() && projectWorkspace.isEmpty()) {
                toast(localized(R.string.choose_the_project_folder_before_uploading));
                return;
            }
            ArrayList<OrbitAssistantImages.Item> selected = new ArrayList<>(attachments());
            Message anchor = editingMessage;
            if (anchor != null) {
                confirmRewind(anchor, trimmed, selected);
                return;
            }
            draft.setText("");
            attachments().clear();
            send(message, selected, takeDraftFiles(), null);
        }

        private ArrayList<JSONObject> takeDraftFiles() {
            ArrayList<JSONObject> pending = fileAttachments();
            ArrayList<JSONObject> files = new ArrayList<>(pending);
            pending.clear();
            return files;
        }

        private void dictation() {
            long generation = chatGeneration;
            host.dictate(text -> activity.runOnUiThread(() -> {
                if (activity.isDestroyed() || currentChat != this || generation != chatGeneration) return;
                if (text == null || text.trim().isEmpty()) {
                    toast(localized(R.string.no_dictation_received));
                    return;
                }
                String separator = draft.length() == 0 ? "" : " ";
                draft.append(separator + text.trim());
                draft.setSelection(draft.length());
            }));
        }

        private boolean hasDraft() {
            return !draft.getText().toString().trim().isEmpty() || !attachments().isEmpty() || !fileAttachments().isEmpty();
        }

        private void submitDraft() {
            if (loadingChat || focusChanging || !hasDraft()) return;
            if (sending) steerDraft();
            else sendDraft();
        }

        void updateComposer() {
            boolean hasDraft = hasDraft();
            if (conversationStart != null && conversationStart.getParent() == feed) {
                int visibility = hasDraft ? View.GONE : View.VISIBLE;
                if (conversationStart.getVisibility() != visibility) {
                    ui.expand(feed);
                    conversationStart.setVisibility(visibility);
                    if (!hasDraft) ui.reveal(conversationStart, 8, 0);
                }
            }
            editBar.setVisibility(editingMessage == null ? View.GONE : View.VISIBLE);
            boolean canSteer = sending && !pendingChatId.isEmpty() && !cancelRequested && hasDraft;
            String glyph = (sending && !canSteer) ? "stop" : "up";
            boolean ready = !loadingChat && !focusChanging
                    && (canSteer || (sending ? !pendingChatId.isEmpty() && !cancelRequested : hasDraft));
            boolean showMic = !hasDraft && !sending && !loadingChat && !focusChanging;
            mic.setVisibility(showMic ? View.VISIBLE : View.GONE);
            sendControl.setVisibility(showMic ? View.GONE : View.VISIBLE);
            draft.setHint(devMode ? localized(prefs.getBoolean("devTeamMode", false)
                    ? R.string.team_prompt : R.string.ask_for_a_change) : localized(R.string.ask_orbita));
            if (!glyph.equals(composerGlyph) || ready != composerReady) {
                boolean animate = !composerGlyph.isEmpty() && !glyph.equals(composerGlyph);
                composerGlyph = glyph;
                composerReady = ready;
                ImageView control = ui.icon(glyph, 19, CHAT_CANVAS);
                control.setContentDescription(localized("stop".equals(glyph) ? R.string.stop : R.string.send));
                ui.clickable(control, CHAT_ACCENT, 15, 0, () -> {
                    if (sending && !hasDraft()) cancelResponse();
                    else submitDraft();
                });
                ui.tactile(control);
                control.setEnabled(ready);
                control.setAlpha(ready ? 1f : .52f);
                sendControl.removeAllViews();
                sendControl.addView(control, new FrameLayout.LayoutParams(MATCH, MATCH));
                if (animate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    control.setAlpha(0f);
                    control.setRotation(sending ? -38f : 38f);
                    control.setScaleX(.52f);
                    control.setScaleY(.52f);
                    control.animate().alpha(ready ? 1f : .52f).rotation(0f).scaleX(1f).scaleY(1f)
                            .setDuration(360).setInterpolator(OrbitAssistantViewVisual.SPRING_BOUNCY).start();
                } else if (ready && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    control.setScaleX(.82f);
                    control.setScaleY(.82f);
                    control.animate().scaleX(1f).scaleY(1f)
                            .setDuration(300).setInterpolator(OrbitAssistantViewVisual.SPRING_BOUNCY).start();
                }
            }
            updateThinking();
            updateStatus();
        }

        private boolean resumeFromDraft() {
            return attachments().isEmpty() && fileAttachments().isEmpty()
                    && !draft.getText().toString().trim().isEmpty() && resumePaused(true);
        }

        private boolean resumePaused(boolean fromDraft) {
            if (!sending || cancelRequested || loadingChat || focusChanging || chatProgress == null
                    || !"paused_quota".equals(chatProgress.optString("state"))
                    || pendingChatId.isEmpty() || !pendingChatId.equals(chatProgress.optString("id"))) return false;
            String pauseId = chatProgress.optString("pause_id");
            if (pauseId.isEmpty()) return false;
            if (pauseId.equals(requestedPause)) return true;
            String text = fromDraft ? draft.getText().toString() : "";
            long generation = chatGeneration;
            requestedPause = pauseId;
            if (fromDraft) draft.setText("");
            updateControl();
            request("chat.resume", json("id", pendingChatId, "pause_id", pauseId, "text", text.trim()), result -> {}, error -> {
                if (generation != chatGeneration || !pauseId.equals(requestedPause)) return;
                requestedPause = "";
                if (currentChat == this) {
                    if (fromDraft && draft.length() == 0) draft.setText(text);
                    updateControl();
                }
                toast(error);
            });
            return true;
        }

        private void steerDraft() {
            if (resumeFromDraft()) return;
            if (!sending || pendingChatId.isEmpty() || cancelRequested) return;
            String rawText = draft.getText().toString().trim();
            ArrayList<OrbitAssistantImages.Item> imageDraft = attachments();
            ArrayList<OrbitAssistantImages.Item> selected = new ArrayList<>(imageDraft);
            ArrayList<JSONObject> fileDraft = fileAttachments();
            ArrayList<JSONObject> files = new ArrayList<>(fileDraft);
            if (rawText.isEmpty() && selected.isEmpty() && files.isEmpty()) return;
            String text = rawText.isEmpty() && files.isEmpty() ? localized(R.string.analyze_the_attached_images) : rawText;
            String id = pendingChatId;
            long generation = chatGeneration;
            draft.setText("");
            imageDraft.clear();
            fileDraft.clear();
            Message steered = new Message(text, true, System.currentTimeMillis() / 1000L, "");
            steered.localImages.addAll(selected);
            steered.localFiles.addAll(files);
            int responseIndex = pendingResponse == null ? -1 : messages.indexOf(pendingResponse);
            if (responseIndex >= 0) {
                messages.add(responseIndex, steered);
                pendingResponse.text = "";
            } else {
                messages.add(steered);
            }
            executionAnchor = steered;
            updateComposer();
            render(true);
            ui.chatArrival(messageRows.get(steered));
            scrollToEnd();
            JSONObject payload = json("id", id, "text", text);
            if (!selected.isEmpty()) {
                JSONArray encoded = new JSONArray();
                for (OrbitAssistantImages.Item item : selected) encoded.put(item.payload());
                put(payload, "images", encoded);
            }
            if (!files.isEmpty()) put(payload, "files", new JSONArray(files));
            request("chat.steer", payload, answer -> {
                if (!id.equals(pendingChatId)) return;
                toast(localized(R.string.instruction_sent_to_orbita));
                if (currentChat == this && chatGeneration == generation) resumePaused(false);
            }, error -> {
                imageDraft.addAll(0, selected.subList(0, Math.min(selected.size(), 4 - imageDraft.size())));
                fileDraft.addAll(0, files.subList(0, Math.min(files.size(), 4 - fileDraft.size())));
                messages.remove(steered);
                if (currentChat == this && chatGeneration == generation) {
                    render();
                    if (!rawText.isEmpty() && draft.getText().toString().trim().isEmpty()) {
                        draft.setText(rawText);
                        draft.setSelection(rawText.length());
                    }
                }
                toast(error);
            });
        }

        private void cancelResponse() {
            if (!sending || pendingChatId.isEmpty() || cancelRequested) return;
            String id = pendingChatId;
            cancelRequested = true;
            resetSubagents();
            updateComposer();
            updateControl();
            drawExecution();
            request("chat.cancel", json("id", id), answer -> {
                if (!id.equals(pendingChatId)) return;
                if (currentChat != null) currentChat.updateStatus();
            }, error -> {
                if (!id.equals(pendingChatId)) return;
                cancelRequested = false;
                if (currentChat != null) {
                    currentChat.updateComposer();
                    currentChat.updateControl();
                    currentChat.drawExecution();
                }
                toast(error);
            });
        }

        void finishResponse(Message response) {
            updateContextUsage();
            View previous = messageRows.get(response);
            boolean firstAppearance = previous == null || previous.getVisibility() != View.VISIBLE;
            animatedMessage = response;
            render(nearEnd());
            animatedMessage = null;
            if (firstAppearance) ui.chatArrival(messageRows.get(response));
        }

        void render() {
            render(true);
        }

        private void render(boolean follow) {
            if (departingBanner != null && departureGeneration != chatGeneration) {
                timeline.removeView(departingBanner);
                departingBanner = null;
            }
            int position = scroll.getScrollY();
            contents.clear();
            messageRows.clear();
            if (execution.getParent() instanceof ViewGroup) ((ViewGroup) execution.getParent()).removeView(execution);
            feed.removeAllViews();
            if (messages.isEmpty()) {
                if (loadingChat) dayMarker(localized(R.string.loading_conversation));
                else if (!sending && (chatError == null || chatError.isEmpty())) addConversationStart();

            } else {
                String previous = "";
                boolean nextResponseHasActivity = false;
                for (Message message : messages) {
                    String date = ui.day(message.at);
                    if (!date.equals(previous) && !date.isEmpty()) dayMarker(date);
                    previous = date;
                    boolean showActivity = nextResponseHasActivity && !message.mine;
                    addMessage(message, showActivity);
                    nextResponseHasActivity = (devMode || hasChatToolActivity()) && message == executionAnchor;
                }
                if (nextResponseHasActivity) addExecution(feed);
            }
            ui.add(feed, approvals, MATCH, WRAP);
            if (chatError != null && !chatError.isEmpty()) {
                TextView error = ui.text(chatError, 12, ROSE);
                ui.padding(error, 12, 10);
                error.setBackground(ui.background(SURFACE, 8, BORDER));
                ui.add(feed, error, MATCH, WRAP);
                if (retryChat != null) {
                    ui.gap(feed, 6);
                    int label = chatDisconnected ? R.string.reconnect_to_chat : R.string.try_again;
                    ui.add(feed, ui.button(localized(label), () -> {
                        if (!sending && retryChat != null) retryChat.run();
                    }), MATCH, 42);
                }
                if (retryChat == null && !sending && !activeSession.isEmpty() && messages.isEmpty()) {
                    ui.gap(feed, 5);
                    ui.add(feed, ui.button(localized(R.string.try_again), () -> readHistory(true)), MATCH, 42);
                }
            }
            rebuildAttachments(null);
            updateComposer();
            updateFolder();
            updateControl();
            drawExecution();
            if (follow) scrollToEnd();
            else {
                long generation = chatGeneration;
                scroll.post(() -> { if (generation == chatGeneration) scroll.scrollTo(0, position); });
            }
        }

        private View conversationStart;
        private OrbitConversationBanner conversationBanner;
        private OrbitConversationBanner departingBanner;
        private long bannerGeneration = -1;
        private long departureGeneration = -1;

        private void addConversationStart() {
            addConversationBanner();
            LinearLayout start = ui.column();
            conversationStart = start;
            start.setVisibility(hasDraft() ? View.GONE : View.VISIBLE);
            ui.padding(start, 14, 13);
            start.setBackground(ui.background(CHAT_SURFACE, 20, CHAT_LINE));
            TextView title = ui.title(localized(devMode ? R.string.project_folder : R.string.new_conversation), 19);
            if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
            ui.add(start, title, MATCH, WRAP);
            ui.gap(start, 9);
            TextView primary = ui.pill(localized(devMode ? R.string.choose_conversation_folder : R.string.write_message),
                    devMode ? "folder" : "message", true, devMode ? this::recentFolders : this::focusDraft);
            primary.setTextColor(CHAT_CANVAS);
            primary.setBackground(ui.ripple(CHAT_ACCENT, 12, 0));
            ui.add(start, primary, MATCH, 44);
            ui.gap(start, 5);
            ui.add(start, ui.pill(localized(R.string.previous_conversations), "clock", false,
                    OrbitAssistantView.this::sessionList), MATCH, 42);
            ui.add(feed, start, MATCH, WRAP);
        }

        private void addConversationBanner() {
            if (conversationBanner == null || bannerGeneration != chatGeneration) {
                conversationBanner = new OrbitConversationBanner(activity);
                bannerGeneration = chatGeneration;
            }
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(MATCH,
                    ui.dp(OrbitConversationBanner.HEIGHT_DP));
            layout.setMargins(-feed.getPaddingLeft(), ui.dp(12), -feed.getPaddingRight(), 0);
            feed.addView(conversationBanner, layout);
        }

        private void departConversationBanner() {
            OrbitConversationBanner banner = conversationBanner;
            if (banner == null || banner.getParent() != feed || !banner.isShown()
                    || banner.getHeight() == 0 || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
            if (departingBanner != null) timeline.removeView(departingBanner);
            FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(MATCH, banner.getHeight());
            position.topMargin = feed.getTop() + banner.getTop() - scroll.getScrollY();
            feed.removeView(banner);
            conversationBanner = null;
            departingBanner = banner;
            departureGeneration = chatGeneration;
            timeline.addView(banner, 0, position);
            banner.launch(() -> {
                timeline.removeView(banner);
                if (banner == departingBanner) departingBanner = null;
            });
        }

        private void dayMarker(String label) {
            TextView date = ui.text(label, 10, MUTED);
            date.setGravity(Gravity.CENTER);
            ui.padding(date, 7, 2);
            LinearLayout divider = ui.row();
            divider.addView(ui.line(), new LinearLayout.LayoutParams(0, 1, 1));
            ui.gap(divider, 5);
            ui.add(divider, date, WRAP, WRAP);
            ui.gap(divider, 5);
            divider.addView(ui.line(), new LinearLayout.LayoutParams(0, 1, 1));
            ui.add(feed, divider, MATCH, WRAP);
            ui.gap(feed, 9);
        }

        private void addExecution(LinearLayout container) {
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(MATCH, WRAP);
            layout.topMargin = ui.dp(4);
            layout.bottomMargin = ui.dp(7);
            container.addView(execution, layout);
        }

        private void showMessageImages(LinearLayout target, Message message) {
            boolean local = !message.localImages.isEmpty();
            int count = local ? message.localImages.size() : message.remoteImages == null ? 0 : message.remoteImages.length();
            if (count == 0) return;
            LinearLayout grid = ui.column();
            for (int index = 0; index < count; index += 2) {
                LinearLayout line = ui.row();
                for (int column = index; column < Math.min(index + 2, count); column++) {
                    final int colIndex = column;
                    ImageView photo = new ImageView(activity);
                    photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    photo.setBackground(ui.background(SURFACE, 10, BORDER));
                    photo.setClipToOutline(true);
                    photo.setContentDescription(localized(R.string.enlarge_image) + (column + 1));
                    final String id;
                    if (local) {
                        OrbitAssistantImages.Item item = message.localImages.get(column);
                        photo.setImageBitmap(item.thumbnail);
                        id = item.id;
                        photo.setOnClickListener(view -> images.load(item, image -> images.show(photo, image)));
                    } else {
                        JSONObject item = message.remoteImages.optJSONObject(column);
                        id = item == null ? "" : item.optString("id");
                        if (!id.isEmpty()) {
                            images.load(id, bitmap -> {
                                photo.setImageBitmap(bitmap);
                                ui.popIn(photo, colIndex * 50);
                            });
                            photo.setOnClickListener(view -> images.load(id, image -> images.show(photo, image)));
                        }
                    }
                    ui.tactile(photo);
                    if (line.getChildCount() > 0) ui.gap(line, 5);
                    int size = message.mine ? 96 : 220;
                    int height = message.mine ? 92 : 220;
                    ui.add(line, photo, size, height);
                }
                ui.add(grid, line, WRAP, WRAP);
                ui.gap(grid, 5);
            }
            ui.add(target, grid, WRAP, WRAP);
        }

        private void messageExtras(LinearLayout row, Message message) {
            if (message.memories != null) {
                boolean saved = array(message.memories, "saved").length() > 0;
                JSONArray ids = new JSONArray();
                for (String type : new String[]{"saved", "recalled"}) {
                    JSONArray group = array(message.memories, type);
                    for (int i = 0; i < group.length(); i++) ids.put(group.optInt(i));
                }
                if (ids.length() > 0) {
                    String session = devMode ? activeSession : "";
                    TextView marker = ui.pill(saved ? localized(R.string.upgraded_memory) : localized(R.string.memory_consulted), "memory", false,
                            () -> memory.open(session, "Órbita Memory", ids));
                    ui.add(row, marker, WRAP, 28);
                    if (pulseMemory == message || animatedMessage == message)
                        ui.radialPulse(marker);
                }
            }
            if (devMode && message.canUndo) {
                LinearLayout action = ui.row();
                ImageView marker = ui.icon("undo", 14, TEXT);
                ui.add(action, marker, 22, 27);
                TextView label = ui.text(localized(R.string.undo_round), 11, TEXT);
                ui.add(action, label, WRAP, 27);
                ui.padding(action, 5, 0);
                ui.materialAction(action, 8, () -> undo(message, action, marker));
                ui.add(row, action, WRAP, 29);
            }
        }

        private void addMessage(Message message, boolean showActivity) {
            LinearLayout row = ui.column();
            row.setGravity(message.mine ? Gravity.END : Gravity.START);
            LinearLayout bubble = ui.column();
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            int maxWidth = Math.min(ui.dp(640), message.mine
                    ? Math.round(width * .84f) - ui.dp(32) : width - ui.dp(54));
            if (message.mine) {
                ui.padding(bubble, 14, 11);
                bubble.setBackground(ui.background(CHAT_SELECTED, 18, 0));
            } else {
                LinearLayout header = ui.row();
                ui.add(header, ui.moon(16), 27, 27);
                ui.gap(header, 9);
                LinearLayout name = ui.column();
                ui.add(name, ui.title("Órbita", 13), MATCH, WRAP);
                ui.flex(header, name);
                if (prefs.getBoolean("chatTimestamps", true)) ui.add(header, clock(message, false), WRAP, WRAP);
                ui.add(row, header, MATCH, 33);
                ui.gap(row, 5);
                if (showActivity) addExecution(row);
                ui.padding(bubble, 13, 11);
                bubble.setBackground(ui.background(CHAT_SURFACE, 13, CHAT_LINE));
            }
            JSONArray sources = message.grounding == null ? null : message.grounding.optJSONArray("sources");
            String rendered = citedText(message);
            if (message.mine) {
                showMessageImages(bubble, message);
                JSONArray files = message.fileMetadata();
                if (files != null) for (int i = 0; i < files.length(); i++) {
                    JSONObject file = files.optJSONObject(i);
                    if (file != null) ui.add(bubble, fileChip(file, null), WRAP, 38);
                }
            }
            if (!(message.mine && rendered.isEmpty() && message.hasFiles())
                    && (message == pendingResponse || message.mine || (!addComparisonCards(bubble, rendered, maxWidth, sources) && !addCodeBlocks(bubble, rendered, maxWidth, sources)))) {
                TextView body = messageText(rendered, maxWidth, true, sources);
                ui.add(bubble, body, WRAP, WRAP);
                contents.put(message, body);
            }
            if (!message.mine) {
                showMessageImages(bubble, message);
                if (message != pendingResponse && devMode) addFileActions(bubble, message.text);
            }
            boolean emptyStreamingBubble = message == pendingResponse && message.text.isEmpty()
                    && (message.remoteImages == null || message.remoteImages.length() == 0);
            bubble.setVisibility(emptyStreamingBubble ? View.GONE : View.VISIBLE);
            ui.add(row, bubble, WRAP, WRAP);
            if (sources != null && sources.length() > 0) addSources(row, message, sources);
            if (message == animatedMessage) {
                for (int i = 0; i < bubble.getChildCount(); i++)
                    ui.reveal(bubble.getChildAt(i), 5, Math.min(i * 40, 320));
            }
            if (message.mine) {
                LinearLayout details = ui.row();
                if (prefs.getBoolean("chatTimestamps", true))
                    ui.add(details, clock(message, !message.id.isEmpty()), WRAP, WRAP);
                if (!message.id.isEmpty()) ui.add(details, ui.iconButton("dots_h", localized(R.string.sent_message_options), 14,
                        () -> messageMenu(message)), 29, 27);
                ui.add(row, details, WRAP, WRAP);
            }
            if (message != pendingResponse && !message.text.isEmpty()) {
                if (!message.mine) {
                    LinearLayout actions = ui.row();
                    ui.add(actions, ui.iconButton("speaker", localized(R.string.ui_listen), 16, () -> host.play(message.text)), 34, 30);
                    ui.add(actions, ui.iconButton("copy", localized(R.string.copy), 15, () -> copyText(localized(R.string.response_from_orbita), message.text)), 34, 30);
                    if (original(message) != null) {
                        ImageView regenerate = ui.icon("regenerate", 15, TEXT);
                        regenerate.setContentDescription(localized(R.string.regenerate_response));
                        ui.clickable(regenerate, 0, 12, 0, () -> regenerate(message, regenerate));
                        ui.tactile(regenerate);
                        ui.add(actions, regenerate, 34, 30);
                    }
                    ui.add(actions, ui.iconButton("dots_h", localized(R.string.message_options), 15, () -> messageMenu(message)), 34, 30);
                    if (pinned().contains(message.id)) ui.add(actions, ui.icon("star", 12, MUTED), 20, 30);
                    ui.add(row, actions, MATCH, 30);
                    messageExtras(row, message);
                }
                bubble.setOnLongClickListener(view -> { messageMenu(message); return true; });
            }
            ui.add(feed, row, MATCH, WRAP);
            ui.gap(feed, 9);
            messageRows.put(message, row);
            boolean hasImages = message.remoteImages != null && message.remoteImages.length() > 0;
            if (message == pendingResponse && message.text.isEmpty() && !hasImages && !showActivity) row.setVisibility(View.GONE);
        }

        private void addFileActions(LinearLayout bubble, String content) {
            String workspace = focusWorkspace.isEmpty() ? projectWorkspace : focusWorkspace;
            if (workspace.isEmpty() || content.indexOf('`') < 0) return;
            String folder = focusWorkspace.isEmpty() ? projectPath : focusPath;
            String folderPrefix = folder.isEmpty() ? "" : folder + "/";
            String workspacePrefix = focusWorkspace.isEmpty() ? folderPrefix : "";
            OrbitChatMarkdown document = OrbitChatMarkdown.parse(content);
            java.util.Set<String> opened = new java.util.HashSet<>();
            for (OrbitChatMarkdown.Run run : document.runs) {
                if (run.style != OrbitChatMarkdown.Style.CODE) continue;
                String token = document.text.substring(run.start, run.end).trim();
                String path = token;
                if (token.startsWith("~/")) {
                    path = token.substring(2);
                    if (!path.startsWith(folderPrefix)) continue;
                    path = workspacePrefix + path.substring(folderPrefix.length());
                } else {
                    if (token.startsWith("/") || token.chars().anyMatch(Character::isWhitespace)) continue;
                    path = workspacePrefix + (token.startsWith("./") ? token.substring(2) : token);
                }
                String name = path.substring(path.lastIndexOf('/') + 1);
                int dot = name.lastIndexOf('.');
                if (dot <= 0 || token.indexOf(':') >= 0) continue;
                String extension = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                if (!"apk".equals(extension) && (mime == null || mime.startsWith("text/")
                        || mime.equals("application/json") || mime.equals("application/xml"))) continue;
                String relative = path;
                if (!opened.add(relative)) continue;
                String label = localized(R.string.open_with) + " · " + name;
                ui.add(bubble, ui.pill(label, "folder", false,
                        () -> work.attachmentInWorkspace(workspace, relative, false)), WRAP, 34);
            }
        }

        private String citedText(Message message) {
            JSONArray citations = message.grounding == null ? null : message.grounding.optJSONArray("citations");
            if (citations == null || citations.length() == 0) return message.text;
            java.util.TreeMap<Integer, java.util.TreeSet<Integer>> offsets = new java.util.TreeMap<>(java.util.Collections.reverseOrder());
            int size = message.text.codePointCount(0, message.text.length());
            for (int i = 0; i < citations.length(); i++) {
                JSONObject cite = citations.optJSONObject(i);
                if (cite == null) continue;
                int end = cite.optInt("end");
                if (end > 0 && end <= size)
                    offsets.computeIfAbsent(end, ignored -> new java.util.TreeSet<>()).add(cite.optInt("source"));
            }
            StringBuilder text = new StringBuilder(message.text);
            offsets.forEach((end, numbers) -> {
                StringBuilder badges = new StringBuilder();
                for (Integer number : numbers) badges.append(" [").append(number).append(']');
                text.insert(message.text.offsetByCodePoints(0, end), badges);
            });
            return text.toString();
        }

        private void addSources(LinearLayout row, Message message, JSONArray sources) {
            LinearLayout group = ui.column();
            android.widget.HorizontalScrollView shelf = new android.widget.HorizontalScrollView(activity);
            shelf.setHorizontalScrollBarEnabled(false);
            LinearLayout details = ui.column();
            JSONArray queries = message.grounding.optJSONArray("queries");
            if (queries != null && queries.length() > 0) {
                ArrayList<String> terms = new ArrayList<>();
                for (int i = 0; i < queries.length(); i++) terms.add(queries.optString(i));
                TextView termsLabel = ui.text(localized(R.string.ui_queries) + android.text.TextUtils.join(" · ", terms), 10, MUTED);
                termsLabel.setMaxLines(3);
                termsLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
                ui.padding(termsLabel, 6, 3);
                ui.add(details, termsLabel, MATCH, WRAP);
            }
            LinearLayout cards = ui.row();
            shelf.addView(cards);
            ui.add(details, shelf, MATCH, WRAP);
            ImageView arrow = ui.icon("down", 12, MUTED);
            LinearLayout toggle = ui.row();
            ui.add(toggle, ui.title(localized(R.string.ui_sources) + sources.length(), 11), WRAP, WRAP);
            ui.add(toggle, arrow, 23, 24);
            ui.padding(toggle, 8, 0);
            details.setVisibility(expandedSources.contains(message.id) ? View.VISIBLE : View.GONE);
            arrow.setRotation(expandedSources.contains(message.id) ? 180 : 0);
            ui.materialAction(toggle, 14, () -> {
                ui.expand(group);
                boolean expanded = !expandedSources.remove(message.id);
                if (expanded) expandedSources.add(message.id);
                details.setVisibility(expanded ? View.VISIBLE : View.GONE);
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    arrow.animate().rotation(expanded ? 180 : 0).setDuration(220).start();
                    if (expanded) for (int i = 0; i < cards.getChildCount(); i++)
                        ui.reveal(cards.getChildAt(i), 6, Math.min(i * 40, 320));
                } else arrow.setRotation(expanded ? 180 : 0);
            });
            ui.add(group, toggle, WRAP, 28);
            ui.gap(group, 4);
            ui.add(group, details, MATCH, WRAP);
            for (int i = 0; i < sources.length(); i++) {
                JSONObject source = sources.optJSONObject(i);
                if (source == null) continue;
                String url = source.optString("url");
                String domain = source.optString("domain");
                String title = source.optString("title", domain);
                LinearLayout card = ui.column();
                ui.padding(card, 9, 7);
                TextView domainLabel = ui.text("[" + (i + 1) + "]  " + domain, 10, MUTED);
                TextView titleLabel = ui.title(title, 12);
                TextView urlLabel = ui.text(url.replaceFirst("^https?://", ""), 10, MUTED);
                ui.single(domainLabel);
                ui.single(titleLabel);
                ui.single(urlLabel);
                ui.add(card, domainLabel, MATCH, WRAP);
                ui.add(card, titleLabel, MATCH, WRAP);
                ui.add(card, urlLabel, MATCH, WRAP);
                ui.clickable(card, SURFACE, 8, BORDER, () -> openLink(url));
                ui.tactile(card);
                if (cards.getChildCount() > 0) ui.gap(cards, 6);
                ui.add(cards, card, 174, WRAP);
            }
            ui.add(row, group, MATCH, WRAP);
        }

        private void openLink(String address) {
            android.net.Uri url = android.net.Uri.parse(address);
            String scheme = url.getScheme();
            String hostName = url.getHost();
            if (hostName == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return;
            if ("localhost".equalsIgnoreCase(hostName) || "127.0.0.1".equals(hostName) || "0.0.0.0".equals(hostName)) {
                dev.openPreviewLink(url);
                return;
            }
            try {
                activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, url));
            } catch (android.content.ActivityNotFoundException error) {
                toast(localized(R.string.no_browser_available));
            }
        }

        private URLSpan link(String url, boolean citation) {
            return new URLSpan(url) {
                @Override public void onClick(View view) { openLink(url); }
                @Override public void updateDrawState(android.text.TextPaint paint) {
                    paint.setColor(citation ? MUTED : TEXT);
                    paint.setUnderlineText(!citation);
                }
            };
        }

        private TextView clock(Message message, boolean delivered) {
            TextView timestamp = ui.text(ui.time(message.at) + (delivered ? "  ✓✓" : ""), 10, MUTED);
            timestamp.setFontFeatureSettings("tnum");
            return timestamp;
        }

        private TextView messageText(String content, int width, boolean format, JSONArray sources) {
            TextView body = ui.text(content, prefs.getInt("chatTextSize", 14), BODY);
            body.setLineSpacing(ui.dp(3), 1.07f);
            body.setTextIsSelectable(!content.isEmpty());
            if (width > 0) body.setMaxWidth(width);
            if (format) applyMarkdown(body, content, sources);
            return body;
        }

        private void applyMarkdown(TextView body, String content, JSONArray sources) {
            OrbitChatMarkdown markdown = OrbitChatMarkdown.parse(content);
            SpannableStringBuilder styled = new SpannableStringBuilder(markdown.text);
            boolean hasLinks = false;
            for (OrbitChatMarkdown.Run run : markdown.runs) {
                switch (run.style) {
                    case BOLD:
                        span(styled, run, new StyleSpan(Typeface.BOLD));
                        break;
                    case ITALIC:
                        span(styled, run, new StyleSpan(Typeface.ITALIC));
                        break;
                    case CODE:
                        span(styled, run, new TypefaceSpan("monospace"));
                        span(styled, run, new RelativeSizeSpan(.92f));
                        span(styled, run, new ForegroundColorSpan(ACCENT));
                        break;
                    case LINK:
                        hasLinks = true;
                        span(styled, run, link(run.target, false));
                        span(styled, run, new ForegroundColorSpan(TEXT));
                        break;
                    case CITATION:
                        JSONObject source = sources == null ? null : sources.optJSONObject(run.level - 1);
                        if (source != null) {
                            hasLinks = true;
                            span(styled, run, link(source.optString("url"), true));
                            span(styled, run, new BackgroundColorSpan(ITEM));
                            span(styled, run, new RelativeSizeSpan(.84f));
                        }
                        break;
                    case HEADING:
                        span(styled, run, new StyleSpan(Typeface.BOLD));
                        span(styled, run, new RelativeSizeSpan(run.level < 3 ? 1.23f : 1.12f));
                        span(styled, run, new ForegroundColorSpan(TEXT));
                        break;
                    case LIST:
                        span(styled, run, new LeadingMarginSpan.Standard(ui.dp(run.level * 10), ui.dp(run.level * 10 + 13)));
                        break;
                    case QUOTE:
                        span(styled, run, new QuoteSpan(TEXT));
                        span(styled, run, new ForegroundColorSpan(MUTED));
                        break;
                }
            }
            body.setText(styled);
            if (!content.isEmpty() && !body.isTextSelectable()) body.setTextIsSelectable(true);
            if (hasLinks) {
                body.setLinkTextColor(TEXT);
                body.setMovementMethod(LinkMovementMethod.getInstance());
            }
        }

        private void span(SpannableStringBuilder target, OrbitChatMarkdown.Run run, Object styling) {
            target.setSpan(styling, run.start, run.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }

        private boolean addComparisonCards(LinearLayout bubble, String source, int width, JSONArray sources) {
            if (CODE_FENCE.matcher(source).find()) return false;
            String[] lines = source.split("\r?\n", -1);
            int start = -1;
            for (int i = 0; i + 2 < lines.length; i++) {
                if (lines[i].trim().startsWith("|") && lines[i + 1].matches("[| :\\-]+")
                        && lines[i + 1].contains("---") && lines[i + 2].trim().startsWith("|")) {
                    start = i;
                    break;
                }
            }
            if (start < 0) return false;
            String before = String.join("\n", java.util.Arrays.copyOfRange(lines, 0, start)).trim();
            if (!before.isEmpty()) ui.add(bubble, messageText(before, width, true, sources), WRAP, WRAP);
            String[] headings = comparisonCells(lines[start]);
            int i = start + 2;
            for (; i < lines.length && lines[i].trim().startsWith("|"); i++) {
                String[] cells = comparisonCells(lines[i]);
                LinearLayout card = ui.column();
                ui.padding(card, 10, 8);
                card.setBackground(ui.background(CHAT_SELECTED, 10, 0));
                ui.gap(bubble, 7);
                for (int col = 0; col < cells.length; col++) {
                    if (cells[col].isEmpty()) continue;
                    if (col > 0 && col < headings.length)
                        ui.add(card, ui.text(headings[col], 10, MUTED), MATCH, WRAP);
                    ui.add(card, messageText(cells[col], width, true, sources), MATCH, WRAP);
                    if (col < cells.length - 1) ui.gap(card, 4);
                }
                ui.add(bubble, card, width, WRAP);
            }
            String after = String.join("\n", java.util.Arrays.copyOfRange(lines, i, lines.length)).trim();
            if (!after.isEmpty()) {
                ui.gap(bubble, 8);
                ui.add(bubble, messageText(after, width, true, sources), WRAP, WRAP);
            }
            return true;
        }

        private String[] comparisonCells(String line) {
            String[] cells = line.trim().replaceFirst("^\\|", "").replaceFirst("\\|$", "").split("\\|", -1);
            for (int i = 0; i < cells.length; i++) cells[i] = cells[i].trim();
            return cells;
        }

        private boolean addCodeBlocks(LinearLayout bubble, String text, int width, JSONArray sources) {
            Matcher starts = CODE_FENCE.matcher(text);
            int cursor = 0;
            boolean found = false;
            while (starts.find(cursor)) {
                String fence = starts.group(1);
                String language = starts.group(2).toLowerCase(Locale.ROOT);
                Matcher closing = OrbitChatMarkdown.fenceEnd(text, fence);
                if (!closing.find(starts.end())) break;
                String prose = text.substring(cursor, starts.start()).trim();
                if (!prose.isEmpty()) ui.add(bubble, messageText(prose, width, true, sources), WRAP, WRAP);
                String code = text.substring(starts.end(), closing.start()).replaceFirst("\\r?\\n$", "");
                if (!code.isEmpty()) codeBlock(bubble, language, code, width);
                else ui.add(bubble, messageText(text.substring(starts.start(), closing.end()), width, false, null), WRAP, WRAP);
                cursor = closing.end();
                found = true;
            }
            if (found) {
                String tail = text.substring(cursor).trim();
                if (!tail.isEmpty()) ui.add(bubble, messageText(tail, width, true, sources), WRAP, WRAP);
            }
            return found;
        }

        private void codeBlock(LinearLayout bubble, String language, String code, int width) {
            LinearLayout card = ui.column();
            ui.padding(card, 9, 6);
            card.setBackground(ui.background(SURFACE, 8, BORDER));
            ui.gap(bubble, 6);
            bubble.addView(card, new LinearLayout.LayoutParams(width, WRAP));
            LinearLayout header = ui.row();
            TextView tag = ui.title(language.isEmpty() ? localized(R.string.code) : language, 11);
            tag.setSingleLine();
            tag.setTextColor(MUTED);
            tag.setTypeface(Typeface.MONOSPACE);
            tag.setEllipsize(TextUtils.TruncateAt.END);
            ui.flex(header, tag);
            ui.add(header, ui.iconButton("copy", localized(R.string.copy_code), 15, () -> copyText(localized(R.string.code), code)), 38, 37);
            if (devMode && code.length() <= 32000 && java.util.Arrays.asList("python", "python3", "py", "bash", "sh",
                    "shell", "zsh", "terminal", "console").contains(language)) {
                ui.add(header, ui.button(localized(R.string.ui_run_2), () -> runCode(language, code)), WRAP, WRAP);
            }
            ui.add(card, header, MATCH, WRAP);
            HorizontalScrollView codeScroll = new HorizontalScrollView(activity);
            codeScroll.setHorizontalScrollBarEnabled(true);
            TextView snippet = ui.text(code, 12, TEXT);
            snippet.setTypeface(Typeface.MONOSPACE);
            snippet.setTextIsSelectable(true);
            snippet.setHorizontallyScrolling(true);
            ui.padding(snippet, 3, 6);
            codeScroll.addView(snippet, new FrameLayout.LayoutParams(WRAP, WRAP));
            ui.add(card, codeScroll, MATCH, WRAP);
            ui.gap(bubble, 6);
        }

        private void runCode(String language, String code) {
            if (focusChanging || loadingChat) return;
            JSONObject input = json("code", code, "language", language, "confirm", true);
            addChatIdentity(input);
            long generation = chatGeneration;
            String folder = focusPath;
            ui.confirm(localized(R.string.ui_run_in_termux), folder.isEmpty() ? localized(R.string.use_the_working_directory_from_this_conversation)
                    : localized(R.string.working_folder) + folder, localized(R.string.ui_run_2), () -> {
                if (generation != chatGeneration || focusChanging || !folder.equals(focusPath)) return;
                request("chat.code.run", input, result -> {
                    JSONObject process = object(result, "process");
                    if (!process.optString("id").isEmpty()) {
                        openTerminal(process);
                    }
                });
            });
        }

        void delta(Message message) {
            TextView text = contents.get(message);
            boolean follow = nearEnd();
            if (text == null) {
                render(follow);
                return;
            }
            applyMarkdown(text, message.text, null);
            if (text.getParent() instanceof View) {
                ((View) text.getParent()).setVisibility(message.text.isEmpty() ? View.GONE : View.VISIBLE);
            }
            View row = messageRows.get(message);
            if (row != null && message.text.isEmpty() && execution.getParent() != row) row.setVisibility(View.GONE);
            if (row != null && !message.text.isEmpty() && row.getVisibility() != View.VISIBLE) {
                row.setVisibility(View.VISIBLE);
                ui.chatArrival(row);
            }
            if (follow) scrollToEnd();
        }

        private boolean nearEnd() {
            return !scroll.canScrollVertically(1)
                    || feed.getHeight() - scroll.getScrollY() - scroll.getHeight() < ui.dp(72);
        }

        private void updateJump() {
            boolean visible = feed.getHeight() - scroll.getScrollY() - scroll.getHeight() > ui.dp(150);
            if (jumpVisible == visible) return;
            jumpVisible = visible;
            jump.animate().cancel();
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                jump.setVisibility(visible ? View.VISIBLE : View.GONE);
                return;
            }
            if (visible) {
                if (jump.getVisibility() != View.VISIBLE) {
                    jump.setAlpha(0f);
                    jump.setScaleX(.58f);
                    jump.setScaleY(.58f);
                    jump.setTranslationY(ui.dp(18));
                    jump.setVisibility(View.VISIBLE);
                }
                jump.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                        .setDuration(360).setInterpolator(OrbitAssistantViewVisual.SPRING_BOUNCY)
                        .withEndAction(null).start();
            } else {
                jump.animate().alpha(0f).scaleX(.62f).scaleY(.62f).translationY(ui.dp(14))
                        .setDuration(190).setInterpolator(OrbitAssistantViewVisual.EASE_OUT_EXPO)
                        .withEndAction(() -> { if (!jumpVisible) jump.setVisibility(View.GONE); }).start();
            }
        }

        private void scrollToEnd() {
            long generation = chatGeneration;
            scroll.post(() -> {
                if (generation != chatGeneration) return;
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    scroll.smoothScrollTo(0, feed.getHeight());
                } else {
                    scroll.scrollTo(0, feed.getHeight());
                }
                updateJump();
            });
        }
    }

    private String controlState(JSONObject job) {
        if (job == null) return "";
        return job.optString("state") + "\n" + job.optString("pause_id") + "\n" + job.optString("approval") + "\n" + job.optString("terminal")
                + "\n" + job.optBoolean("monitor_waiting") + "\n" + job.optDouble("wake_at", 0)
                + "\n" + job.optBoolean("plan_mode");
    }

    void presentApproval(String kind, JSONObject job, Consumer<JSONObject> next) {
        String id = job.optString("id");
        if (job.optString("state").equals("unknown")) {
            ui.confirm(localized(R.string.uncertain_execution), localized(R.string.end_follow_up_without_repeating_the_order), localized(R.string.ui_end_2),
                    () -> request(kind + ".cancel", json("id", id), next));
            return;
        }
        Object payload = job.opt("approval");
        if (payload instanceof JSONArray) {
            JSONArray controls = (JSONArray) payload;
            if (controls.length() == 1 && controls.optJSONObject(0) != null) {
                presentControl(kind, id, controls.optJSONObject(0), next);
            } else {
                ArrayList<JSONObject> options = new ArrayList<>();
                ArrayList<String> labels = new ArrayList<>();
                for (int i = 0; i < controls.length(); i++) {
                    JSONObject item = controls.optJSONObject(i);
                    if (item == null) continue;
                    options.add(item);
                    labels.add(item.optString("title", localized(R.string.decision) + (i + 1)));
                }
                if (options.isEmpty()) toast(localized(R.string.the_bridge_has_not_yet_provided_details));
                else ui.choose(localized(R.string.pending_decisions), labels.toArray(new String[0]),
                        i -> presentControl(kind, id, options.get(i), next));
            }
        } else if (payload instanceof JSONObject) {
            presentControl(kind, id, (JSONObject) payload, next);
        } else {
            toast(localized(R.string.the_bridge_has_not_yet_provided_details));
        }
    }

    private void showCheckpoints() {
        if (activeSession.isEmpty()) {
            toast(localized(R.string.open_a_conversation_with_changes));
            return;
        }
        String session = activeSession;
        request("chat.checkpoints", json("session_id", session), result -> {
            JSONArray items = array(result, "items");
            ArrayList<JSONObject> points = new ArrayList<>();
            ArrayList<String> labels = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null || !"applied".equals(item.optString("state"))) continue;
                JSONArray paths = item.optJSONArray("paths");
                int count = paths == null ? 0 : paths.length();
                points.add(item);
                labels.add(ui.ago(item.optLong("created_at")) + " · " + count + localized(R.string.file_s)
                        + (count == 0 ? "" : "\n" + paths.optString(0)));
            }
            if (points.isEmpty()) {
                toast(localized(R.string.no_restore_points_in_this_conversation));
                return;
            }
            ui.choose(localized(R.string.conversation_points), labels.toArray(new String[0]), index -> {
                if (!activeSession.equals(session)) return;
                restoreCheckpoint(session, points.get(index).optString("id"));
            });
        });
    }

    private void restoreCheckpoint(String session, String checkpoint) {
        if (session.isEmpty() || !session.equals(activeSession)) return;
        JSONObject input = json("session_id", session, "checkpoint_id", checkpoint);
        request("chat.restore.preview", input, review -> {
            if (!activeSession.equals(session)) return;
            OrbitAssistantSheet.Builder sheet = new OrbitAssistantSheet.Builder(ui)
                    .setTitle(localized(R.string.restore_files))
                    .setMessage(localized(R.string.return_the_files_to_before_the_chosen))
                    .setNegativeButton(localized(R.string.cancel), null)
                    .setPositiveButton(localized(R.string.ui_restore), (dialog, which) -> {
                        if (!activeSession.equals(session)) return;
                        request("chat.restore.apply", put(input, "review", review.optString("review")), restored -> {
                            if (currentChat != null && activeSession.equals(session)) currentChat.dev.refreshFilesAndGit();
                            toast(localized(R.string.files_restored));
                        });
                    });
            addDiff(sheet, review.optString("diff"));
            sheet.show();
        });
    }

    private View notebookReview(JSONObject notebook) {
        String mode = notebook.optString("edit_mode");
        String type = notebook.optString("cell_type", "code");
        String id = notebook.isNull("cell_id") ? "" : notebook.optString("cell_id");
        LinearLayout card = ui.boxed(14);
        int title = mode.equals("insert") ? R.string.notebook_insert
                : mode.equals("delete") ? R.string.notebook_delete : R.string.notebook_replace;
        ui.add(card, ui.title(localized(title), 15), MATCH, WRAP);
        TextView metadata = ui.text(type + (id.isEmpty() ? "" : " · " + id), 12, MUTED);
        metadata.setTypeface(Typeface.MONOSPACE);
        ui.add(card, metadata, MATCH, WRAP);
        ui.add(card, ui.text(activity.getString(R.string.notebook_count,
                notebook.optInt("total_cells_before"), notebook.optInt("total_cells_after")), 12, MUTED), MATCH, WRAP);
        if (!mode.equals("insert"))
            addNotebookSource(card, R.string.notebook_before, "−", notebook.optString("before_source"), ERROR, 0xff261316);
        if (!mode.equals("delete"))
            addNotebookSource(card, R.string.notebook_after, "+", notebook.optString("after_source"), GREEN, 0xff12231a);
        return card;
    }

    private void addNotebookSource(LinearLayout card, int title, String sign, String source, int tint, int fill) {
        ui.gap(card, 10);
        TextView heading = ui.title(sign + " " + localized(title), 12);
        heading.setTextColor(tint);
        heading.setPadding(ui.dp(4), 0, 0, ui.dp(3));
        ui.add(card, heading, MATCH, WRAP);
        View code = OrbitDiffView.code(ui, source.isEmpty() ? localized(R.string.notebook_empty_cell) : source);
        code.setBackground(ui.background(fill, 8, BORDER));
        ui.add(card, code, MATCH, WRAP);
    }

    private void addDiff(OrbitAssistantSheet.Builder sheet, String diff) {
        if (diff.isEmpty()) return;
        sheet.setView(new OrbitDiffView(ui, diff).content(0));
    }

    private static boolean teamRequest(String tool) {
        return tool.equals("TeamCreate") || tool.equals("SendMessage") || tool.equals("TeamDelete") || tool.equals("TeamDiscuss");
    }

    private static int teamTitle(String tool) {
        switch (tool) {
            case "TeamCreate": return R.string.team_create_title;
            case "TeamDelete": return R.string.team_close_title;
            case "TeamDiscuss": return R.string.team_discuss_title;
            default: return R.string.team_assign_title;
        }
    }

    private static JSONObject coordinationOf(JSONObject control) {
        JSONObject structured = control.optJSONObject("coordination");
        if (structured != null) return structured;
        try { return new JSONObject(control.optString("description")); }
        catch (JSONException unavailable) { return new JSONObject(); }
    }

    private void presentTeamDecision(String kind, JSONObject input, JSONObject control, Consumer<JSONObject> next) {
        JSONObject coordination = coordinationOf(control);
        String tool = control.optString("title");
        LinearLayout body = ui.column();
        LinearLayout meta = ui.row();
        String target = coordination.optString(tool.equals("SendMessage") ? "recipient" : "name");
        ui.flex(meta, ui.title(OrbitSubagentSheet.displayName(target), 15));
        if (tool.equals("SendMessage") || tool.equals("TeamDiscuss")) {
            boolean editable = tool.equals("SendMessage") && coordination.optString("mode").equals("implementation");
            ui.add(meta, ui.text(localized(editable ? R.string.team_implementation : R.string.team_scope_readonly), 11, MUTED), WRAP, WRAP);
        }
        ui.add(body, meta, MATCH, WRAP);
        String context = coordination.optString(tool.equals("TeamDiscuss") ? "topic" : "message");
        if (!context.isEmpty()) {
            ui.gap(body, 10);
            LinearLayout brief = ui.column();
            brief.setBackground(ui.background(ITEM, 8, 0));
            ui.padding(brief, 12, 9);
            addTeamMarkdown(brief, context);
            ui.add(body, brief, MATCH, WRAP);
        }
        JSONArray members = array(coordination, "members");
        if (members.length() > 0) {
            ui.gap(body, 10);
            ArrayList<String> names = new ArrayList<>();
            for (int i = 0; i < members.length(); i++)
                names.add(OrbitSubagentSheet.displayName(members.optString(i)));
            ui.add(body, ui.text(String.join("  ·  ", names), 12, MUTED), MATCH, WRAP);
        }
        if (tool.equals("TeamDiscuss")) {
            ui.gap(body, 6);
            ui.add(body, ui.text(localized(R.string.team_discuss_details), 12, MUTED), MATCH, WRAP);
        }
        if (target.isEmpty() && context.isEmpty() && members.length() == 0) {
            ui.add(body, ui.text(control.optString("description"), 13, BODY), MATCH, WRAP);
        }
        new OrbitAssistantSheet.Builder(ui).setTitle(localized(teamTitle(tool))).setView(body)
                .setNegativeButton(localized(R.string.ui_decline), (dialog, which) -> request(kind + ".reject", input, next))
                .setPositiveButton(localized(teamTitle(tool)), (dialog, which) -> request(kind + ".approve", input, next))
                .show();
    }

    private void presentControl(String kind, String id, JSONObject control, Consumer<JSONObject> next) {
        String controlId = control.optString("request_id", control.optString("prompt_id"));
        JSONObject input = json("id", id);
        if (!controlId.isEmpty()) put(input, "request_id", controlId);
        if (teamRequest(control.optString("title"))) {
            presentTeamDecision(kind, input, control, next);
            return;
        }
        String question = control.optString("question");
        String type = control.optString("type", control.optString("kind"));
        String subagent = control.optString("subagent");
        if (!question.isEmpty() || type.contains("clarif")) {
            ui.ask(subagent.isEmpty() ? localized(R.string.question_from_orbita) : subagent, question.isEmpty() ? localized(R.string.your_answer) : question, "", true,
                    answer -> request(kind + ".approve", put(input, "answer", answer), next));
            return;
        }
        JSONArray steps = control.optJSONArray("steps");
        boolean teamEdit = control.optBoolean("team_edit");
        StringBuilder description = new StringBuilder(teamEdit ? "" : control.optString("description",
                control.optString("command", control.optString("prompt", localized(R.string.allow_this_action_once)))));
        if (control.has("monitor_source")) description.append("\n\n").append(control.optString("command"));
        if (steps != null) for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            if (step != null) {
                JSONObject args = step.optJSONObject("payload");
                if (description.length() > 0) description.append("\n");
                description.append(i + 1).append(". ").append(operationName(step.optString("action")));
                if (args != null) {
                    String path = args.optString("path"), destination = args.optString("destination");
                    if (!path.isEmpty()) description.append(" · ").append(path);
                    if (!destination.isEmpty()) description.append(" → ").append(destination);
                }
            }
        }
        JSONObject notebook = control.optJSONObject("notebook_summary");
        JSONObject coordination = control.optJSONObject("coordination");
        String tool = control.optString("title");
        if (tool.equals("ScheduleWakeup")) {
            JSONObject schedule = coordination == null ? coordinationOf(control) : coordination;
            if (schedule.has("delay_seconds")) {
                description.setLength(0);
                description.append(activity.getString(R.string.mvp_schedule_approval, schedule.optInt("delay_seconds")));
            }
        }
        OrbitAssistantSheet.Builder sheet = new OrbitAssistantSheet.Builder(ui)
                .setTitle(teamEdit ? localized(R.string.team_edit_review)
                        : notebook != null ? localized(R.string.notebook_cell)
                        : tool.equals("ScheduleWakeup") ? localized(R.string.mvp_title_wakeup)
                        : type.equals("skill_proposal") ? localized(R.string.skills_review_title)
                        : control.has("monitor_source") ? localized(R.string.monitor_title)
                        : subagent.isEmpty() ? localized(R.string.authorize_orbita_action) : localized(R.string.ui_approve_2) + subagent)
                .setMessage(notebook == null ? description : notebook.optString("path"))
                .setNeutralButton(localized(R.string.not_now), null);
        if (notebook == null) addDiff(sheet, control.optString("diff"));
        else sheet.setView(notebookReview(notebook));
        sheet
                .setNegativeButton(localized(R.string.ui_decline), (dialog, which) -> request(kind + ".reject", input, next))
                .setPositiveButton(localized(R.string.ui_approve_3), (dialog, which) -> request(kind + ".approve", input, next)).show();
    }

    private static class Message {
        String text;
        final boolean mine;
        final long at;
        String id;
        JSONObject grounding;
        JSONObject memories;
        JSONArray remoteImages;
        JSONArray remoteFiles;
        final ArrayList<JSONObject> localFiles = new ArrayList<>();

        JSONArray fileMetadata() {
            return remoteFiles != null && remoteFiles.length() > 0 ? remoteFiles : new JSONArray(localFiles);
        }

        boolean hasFiles() {
            return fileMetadata().length() > 0;
        }
        boolean canUndo;
        final ArrayList<OrbitAssistantImages.Item> localImages = new ArrayList<>();

        Message(String text, boolean mine, long at, String id) {
            this.text = text;
            this.mine = mine;
            this.at = at;
            this.id = id;
        }
    }

    static JSONObject json(Object... entries) {
        JSONObject result = new JSONObject();
        for (int i = 0; i + 1 < entries.length; i += 2) put(result, entries[i].toString(), entries[i + 1]);
        return result;
    }

    static JSONObject put(JSONObject result, String key, Object value) {
        try { result.put(key, value); } catch (JSONException ignored) { }
        return result;
    }

    private static JSONObject object(JSONObject data, String key) {
        JSONObject value = data.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    static JSONArray array(JSONObject object, String key) {
        JSONArray value = object.optJSONArray(key);
        return value == null ? new JSONArray() : value;
    }
}
