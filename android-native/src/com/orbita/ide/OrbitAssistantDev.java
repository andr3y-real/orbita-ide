package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantView.put;
import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitAssistantDev {
    interface FileQuestion {
        void ask(String name, String question, String content, long size);
    }

    private static final java.util.regex.Pattern TERMINAL_STYLE = java.util.regex.Pattern.compile("\u001b\\[[0-?]*[ -/]*[@-~]");

    final LinearLayout surface;
    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;
    private final Runnable chooseFolder;
    private final FileQuestion askFile;
    private final Runnable chooseModel;
    private final Runnable openContext;
    private final Consumer<Boolean> previewStatus;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> expandedFolders = new HashSet<>();
    private final Set<String> modified = new HashSet<>();
    private final LinkedHashMap<String, JSONObject> sessions = new LinkedHashMap<>();
    private final LinkedHashMap<String, String[]> editorDrafts = new LinkedHashMap<>();
    private final LinkedHashMap<String, String> terminalDrafts = new LinkedHashMap<>();
    private final ArrayList<String> terminalHistory = new ArrayList<>();
    private final StringBuilder terminalLog = new StringBuilder();
    private String workspace = "";
    private String modelLabel = localized(R.string.model);
    private TextView fileModel;
    private TextView fileContextPill;
    private JSONObject currentUsage;
    private String directory = "";
    private String filePath = "";
    private String fileDraft = "";
    private String fileQuery = "";
    private String commitDraft = "";
    private String activeProcess = "";
    private String previewProcess = "";
    private String cursor = "0";
    private String sendingTerminalInput = "";
    private boolean terminalActive;
    private boolean attached;
    private boolean previewPending;
    private boolean gitBusy;
    private int tab;
    private int revision;
    private int fileRevision;
    private int selectedHistory;
    private final LinkedHashMap<String, View> fileRows = new LinkedHashMap<>();
    private LinearLayout fileTree;
    private LinearLayout filePreview;
    private TextView terminalOutput;
    private ScrollView terminalViewport;
    private EditText command;
    private TextView terminalLabel;
    private TextView stop;
    private TextView previewButton;
    private TextView terminalSend;

    OrbitAssistantDev(OrbitAssistantView owner, Runnable chooseFolder, FileQuestion askFile, Runnable chooseModel,
            Runnable openContext, Consumer<Boolean> previewStatus) {
        this.owner = owner;
        this.ui = owner.ui;
        this.chooseFolder = chooseFolder;
        this.askFile = askFile;
        this.chooseModel = chooseModel;
        this.openContext = openContext;
        this.previewStatus = previewStatus;
        surface = ui.column();
        ui.padding(surface, 11, 8);
    }

    void setModelLabel(String label) {
        modelLabel = label;
        if (fileModel != null) fileModel.setText(label);
    }

    void setUsage(JSONObject usage) {
        currentUsage = usage;
        if (fileContextPill != null) OrbitContextSheet.styleContextPill(ui, fileContextPill, usage);
    }

    void scope(String workspace, String directory) {
        if (this.workspace.equals(workspace) && this.directory.equals(directory)) return;
        this.workspace = workspace;
        this.directory = directory;
        expandedFolders.clear();
        modified.clear();
        filePath = "";
        fileDraft = "";
        fileQuery = "";
        commitDraft = "";
        activeProcess = "";
        previewProcess = "";
        sessions.clear();
        terminalDrafts.clear();
        terminalHistory.clear();
        clearTerminal();
        previewStatus.accept(false);
        discoverPreview();
        if (tab > 0) draw();
    }

    void setAttached(boolean attached) {
        this.attached = attached;
        if (attached && tab == 2) poll(activeProcess, revision);
    }

    void open(int selected, int direction) {
        if (selected == tab) return;
        tab = selected;
        draw();
        if (direction != 0 && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            surface.animate().cancel();
            surface.setAlpha(.35f);
            surface.setTranslationX(ui.dp(12 * direction));
            surface.animate().alpha(1).translationX(0).setDuration(220)
                    .setInterpolator(OrbitAssistantViewVisual.EASE_OUT).start();
        }
    }

    void refreshFilesAndGit() {
        modified.clear();
        filePath = "";
        fileDraft = "";
        if (tab == 1 || tab == 3) draw();
    }

    void hide() {
        if (tab == 0) return;
        tab = 0;
        revision++;
    }

    private void draw() {
        revision++;
        surface.removeAllViews();
        fileModel = null;
        fileContextPill = null;
        if (workspace.isEmpty() && (tab != 2 || activeProcess.isEmpty())) {
            ui.add(surface, ui.pill(localized(R.string.choose_folder), "folder", false, chooseFolder), WRAP, 36);
            return;
        }
        if (tab == 1) files();
        if (tab == 2) terminal();
        if (tab == 3) git();
    }

    private JSONObject scoped(String path) {
        return json("workspace", workspace, "path", path);
    }

    private static String text(EditText field) { return field.getText().toString(); }

    private static String name(String path) { return path.substring(path.lastIndexOf('/') + 1); }

    private static JSONObject data(JSONObject result, String key) {
        JSONObject value = result.optJSONObject(key);
        return value == null ? new JSONObject() : value;
    }

    private static JSONArray items(JSONObject result, String key) {
        JSONArray value = result.optJSONArray(key);
        return value == null ? new JSONArray() : value;
    }

    private void watch(EditText field, Consumer<String> change) {
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) { change.accept(value.toString()); }
            @Override public void afterTextChanged(Editable value) { }
        });
    }

    private EditText compactField(String hint, String value) {
        EditText field = ui.field(hint, value, false);
        field.setTextSize(12);
        field.setMinHeight(0);
        field.setSelectAllOnFocus(false);
        ui.padding(field, 10, 4);
        return field;
    }

    private View smallIcon(String icon, String label, Runnable action) {
        View button = ui.iconButton(icon, label, 15, action);
        ui.clickable(button, ITEM, 7, BORDER, action);
        return button;
    }

    private void clipboard(String label, String value) {
        ClipboardManager clipboard = (ClipboardManager) owner.activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(label, value));
        owner.toast(localized(R.string.ui_copied));
    }

    private void files() {
        LinearLayout toolbar = ui.row();
        EditText search = compactField(localized(R.string.search_file), fileQuery);
        ui.flex(toolbar, search);
        ui.gap(toolbar, 7);
        ui.add(toolbar, ui.pill(localized(R.string.new_file_short), "plus", false, () -> createFile(false)), WRAP, 32);
        ui.gap(toolbar, 6);
        ui.add(toolbar, smallIcon("folder_add", localized(R.string.new_folder), () -> createFile(true)), 34, 32);
        ui.gap(toolbar, 6);
        ui.add(toolbar, importButton(directory), 34, 32);
        ui.add(surface, toolbar, MATCH, 36);
        ui.gap(surface, 6);
        ScrollView tree = ui.scroll();
        fileTree = ui.column();
        tree.addView(fileTree);
        ui.flex(surface, tree);
        filePreview = ui.column();
        ui.add(surface, filePreview, MATCH, WRAP);
        if (!filePath.isEmpty()) readFile(filePath);
        final int page = revision;
        watch(search, query -> {
            fileQuery = query;
            int request = ++fileRevision;
            handler.postDelayed(() -> {
                if (revision == page && fileRevision == request) loadFiles();
            }, 240);
        });
        owner.request("workspace.git.status", scoped(directory), result -> {
            if (page != revision) return;
            modified.clear();
            JSONArray changes = items(result, "changes");
            for (int i = 0; i < changes.length(); i++) {
                JSONObject item = changes.optJSONObject(i);
                if (item != null) modified.add(item.optString("path"));
            }
            loadFiles();
        }, error -> { });
        loadFiles();
    }

    private void loadFiles() {
        fileTree.removeAllViews();
        fileRows.clear();
        int request = ++fileRevision;
        String query = fileQuery.trim();
        if (query.isEmpty()) loadFolder(directory, fileTree, 0, request);
        else owner.request("files.search", put(put(scoped(directory), "query", query), "content", false), result -> {
            if (request != fileRevision || tab != 1) return;
            renderEntries(fileTree, items(result, "entries"), 0, request, true);
        }, error -> {
            if (request == fileRevision && tab == 1) ui.add(fileTree, ui.text(error, 12, MUTED), MATCH, WRAP);
        });
    }

    private void loadFolder(String path, LinearLayout target, int depth, int request) {
        if (depth > 14) return;
        owner.request("files.list", scoped(path), result -> {
            if (tab != 1 || request != fileRevision) return;
            target.removeAllViews();
            renderEntries(target, items(result, "entries"), depth, request, false);
        }, error -> {
            if (tab == 1 && request == fileRevision) ui.add(target, ui.text(error, 12, MUTED), MATCH, WRAP);
        });
    }

    private void renderEntries(LinearLayout target, JSONArray entries, int depth, int request, boolean search) {
        if (entries.length() == 0) ui.add(target, ui.text(search ? localized(R.string.no_files_found) : localized(R.string.empty_folder), 12, MUTED), MATCH, 33);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) continue;
            String path = entry.optString("path");
            boolean folder = "directory".equals(entry.optString("kind"));
            LinearLayout node = ui.column();
            LinearLayout row = ui.row();
            row.setPadding(ui.dp(3 + depth * 13), 0, ui.dp(7), 0);
            View chevron = ui.icon("chevron", 10, MUTED);
            if (folder) ui.add(row, chevron, 14, 23);
            else ui.gap(row, 14);
            ui.add(row, ui.icon(folder ? "folder" : "file", 15, TEXT), 20, 24);
            ui.gap(row, 4);
            TextView label = ui.text(entry.optString("name") + (folder ? "/" : ""), 13, TEXT);
            ui.single(label);
            ui.flex(row, label);
            if (modified.contains(path)) ui.add(row, ui.text("• M", 11, TEXT), WRAP, WRAP);
            if (folder) ui.add(row, importButton(path), 30, 26);
            else if (previewable(entry)) {
                String previewLabel = owner.activity.getString(R.string.preview_named_file, entry.optString("name"));
                View preview = smallIcon("play", previewLabel, () -> previewFile(path));
                preview.setTooltipText(previewLabel);
                ui.add(row, preview, 30, 26);
            }
            ui.add(row, smallIcon("dots", localized(R.string.file_actions), () -> fileActions(entry)), 30, 26);
            row.setOnLongClickListener(view -> { fileActions(entry); return true; });
            LinearLayout children = ui.column();
            boolean expanded = folder && expandedFolders.contains(path);
            children.setVisibility(expanded ? View.VISIBLE : View.GONE);
            chevron.setRotation(expanded ? 90 : 0);
            ui.clickable(row, path.equals(filePath) ? ITEM : BG, 5, 0, () -> {
                if (!folder) {
                    if (!filePath.equals(path)) {
                        fileDraft = "";
                        for (View selected : fileRows.values()) selected.setBackground(ui.ripple(BG, 5, 0));
                        row.setBackground(ui.ripple(ITEM, 5, 0));
                    }
                    readFile(path);
                    return;
                }
                ui.expand(node);
                boolean show = children.getVisibility() != View.VISIBLE;
                if (show) expandedFolders.add(path);
                else expandedFolders.remove(path);
                children.setVisibility(show ? View.VISIBLE : View.GONE);
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) chevron.animate().rotation(show ? 90 : 0).setDuration(200).start();
                else chevron.setRotation(show ? 90 : 0);
                if (show && children.getChildCount() == 0) loadFolder(path, children, depth + 1, request);
            });
            if (!folder) fileRows.put(path, row);
            ui.add(node, row, MATCH, 29);
            if (folder) ui.add(node, children, MATCH, WRAP);
            ui.add(target, node, MATCH, WRAP);
            if (expanded) loadFolder(path, children, depth + 1, request);
        }
    }

    private View importButton(String folder) {
        String label = folder.equals(directory) ? localized(R.string.project_import_from_phone)
                : owner.activity.getString(R.string.project_import_into, name(folder));
        View control = smallIcon("download", label, () -> importFiles(folder));
        control.setTooltipText(label);
        return control;
    }

    private void importFiles(String folder) {
        if (workspace.isEmpty()) {
            chooseFolder.run();
            return;
        }
        String destination = workspace;
        int page = revision;
        owner.documents.pickForProject(sources -> {
            if (revision != page || tab != 1 || !workspace.equals(destination)) return;
            owner.toast(localized(R.string.project_import_working));
            owner.host.importFiles(destination, folder, sources, new OrbitAssistantView.Result() {
                @Override public void success(JSONObject result) {
                    int count = result.optInt("imported");
                    JSONArray errors = result.optJSONArray("errors");
                    if (count > 0 && revision == page && tab == 1 && workspace.equals(destination)) {
                        if (!folder.equals(directory)) expandedFolders.add(folder);
                        loadFiles();
                    }
                    String summary = count > 0 ? owner.activity.getResources().getQuantityString(
                            R.plurals.project_import_count, count, count) : "";
                    if (errors != null && errors.length() > 0) {
                        String first = errors.optString(0);
                        summary = summary.isEmpty() ? first : summary + "\n" + first;
                    }
                    if (!summary.isEmpty()) owner.toast(summary);
                }

                @Override public void failure(String message) {
                    owner.toast(message);
                }
            });
        });
    }

    private void createFile(boolean folder) {
        String selectedWorkspace = workspace;
        String base = directory;
        ui.ask(folder ? localized(R.string.new_folder) : localized(R.string.new_file), localized(R.string.path_relative_to_the_project_folder), "", false, value -> {
            String path = base.isEmpty() ? value : base + "/" + value;
            JSONObject input = json("workspace", selectedWorkspace, "path", path);
            if (!folder) {
                put(input, "text", "");
                put(input, "version", "");
            }
            owner.request(folder ? "files.mkdir" : "files.write", input, result -> {
                if (tab != 1 || !workspace.equals(selectedWorkspace)) return;
                loadFiles();
                if (!folder) readFile(path);
            });
        });
    }

    private void readFile(String path) {
        if (!filePath.equals(path)) fileDraft = "";
        filePath = path;
        int page = revision;
        owner.request("files.read", scoped(path), result -> {
            if (revision != page || !filePath.equals(path)) return;
            showFile(path, result);
        }, error -> {
            if (revision == page && filePath.equals(path)) owner.toast(error);
        });
    }

    private String projectRelative(String path) {
        return !directory.isEmpty() && path.startsWith(directory + "/") ? path.substring(directory.length() + 1) : path;
    }

    private void showFile(String path, JSONObject result) {
        filePreview.removeAllViews();
        LinearLayout card = ui.boxed(7);
        LinearLayout header = ui.row();
        ui.add(header, ui.icon("file", 15, TEXT), 22, 28);
        TextView title = ui.title(name(path), 13);
        ui.single(title);
        ui.flex(header, title);
        String raw = result.isNull("text") ? "" : result.optString("text");
        if (previewable(data(result, "entry"))) {
            ui.add(header, ui.pill(localized(R.string.preview), "play", false, () -> previewFile(path)), WRAP, 27);
            ui.gap(header, 5);
        }
        if (result.optBoolean("editable")) {
            ui.add(header, ui.pill(localized(R.string.edit), "edit", false, () -> editFile(path, raw, result.optString("version"))), WRAP, 27);
            ui.gap(header, 5);
        }
        if (result.isNull("text")) {
            ui.add(header, ui.pill(localized(R.string.open_with), "folder", false,
                    () -> owner.work.attachmentInWorkspace(workspace, path, false)), WRAP, 27);
            ui.add(card, header, MATCH, 32);
            ui.add(filePreview, card, MATCH, WRAP);
            return;
        }
        ui.add(header, smallIcon("expand", localized(R.string.expand_file), () -> new OrbitAssistantSheet.Builder(ui)
                .setTitle(path).setView(code(raw, 450)).setPositiveButton(localized(R.string.close), null).show()), 29, 27);
        ui.add(card, header, MATCH, 32);
        card.addView(ui.line(), new LinearLayout.LayoutParams(MATCH, 1));
        int max = Math.max(75, Math.min(220, owner.activity.getResources().getConfiguration().screenHeightDp / 4));
        ui.add(card, code(raw, max), MATCH, WRAP);
        ui.add(filePreview, card, MATCH, WRAP);
        ui.gap(filePreview, 7);
        filePreview.addView(ui.line(), new LinearLayout.LayoutParams(MATCH, 1));
        LinearLayout fileModelRow = ui.row();
        fileModel = ui.text(modelLabel, 11, MUTED);
        ui.single(fileModel);
        ui.clickable(fileModel, BG, 0, 0, chooseModel);
        ui.flex(fileModelRow, fileModel);
        fileContextPill = ui.text("", 10, MUTED);
        ui.padding(fileContextPill, 7, 0);
        fileContextPill.setGravity(Gravity.CENTER);
        fileContextPill.setFontFeatureSettings("tnum");
        ui.single(fileContextPill);
        fileContextPill.setOnClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            if (openContext != null) openContext.run();
        });
        ui.tactile(fileContextPill);
        OrbitContextSheet.styleContextPill(ui, fileContextPill, currentUsage);
        ui.add(fileModelRow, fileContextPill, WRAP, 23);
        ui.add(filePreview, fileModelRow, MATCH, 28);
        LinearLayout composer = ui.row();
        ui.padding(composer, 4, 3);
        composer.setBackground(ui.background(SURFACE, 14, BORDER));
        EditText question = compactField(localized(R.string.ask_about) + name(path) + "...", fileDraft);
        question.setOnFocusChangeListener(null);
        question.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        question.setImeOptions(EditorInfo.IME_ACTION_SEND);
        watch(question, value -> fileDraft = value);
        JSONObject entry = result.optJSONObject("entry");
        long size = entry == null ? -1 : entry.optLong("size", -1);
        Consumer<String> addFile = value -> {
            if (result.isNull("text") || size < 0 || size > 256 * 1024) {
                owner.toast(localized(R.string.attach_a_text_file_of_up_to));
                return;
            }
            askFile.ask(name(path), value, raw, size);
        };
        Runnable attach = () -> addFile.accept("");
        Runnable ask = () -> {
            String value = text(question).trim();
            if (value.isEmpty()) {
                attach.run();
                return;
            }
            ui.confirm(localized(R.string.ask_about) + name(path), localized(R.string.use_the_file_as_context_and_send),
                    localized(R.string.send), () -> addFile.accept(value));
        };
        ui.add(composer, ui.iconButton("plus", localized(R.string.add_file_to_draft), 15, attach), 32, 34);
        ui.flex(composer, question);
        ui.add(composer, ui.pill("↑", null, true, ask), 32, 31);
        question.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            ask.run();
            return true;
        });
        ui.add(filePreview, composer, MATCH, WRAP);
    }

    private void editFile(String path, String raw, String version) {
        String selectedWorkspace = workspace;
        String key = workspace + "|" + path;
        String[] draft = editorDrafts.get(key);
        String initial = draft != null && version.equals(draft[0]) ? draft[1] : raw;
        if (draft != null && !version.equals(draft[0])) {
            ui.confirm(localized(R.string.editor_draft_conflict), localized(R.string.editor_draft_conflict_detail),
                    localized(R.string.editor_use_draft), () -> openEditor(path, raw, version, selectedWorkspace, key, draft[1]));
            return;
        }
        openEditor(path, raw, version, selectedWorkspace, key, initial);
    }

    private void openEditor(String path, String raw, String version, String selectedWorkspace, String key, String initial) {
        openEditor(path, raw, version, selectedWorkspace, key, initial, -1, 0);
    }

    private void openEditor(String path, String raw, String version, String selectedWorkspace, String key,
                            String initial, int line, int column) {
        OrbitCodeEditor editor = new OrbitCodeEditor(ui, path, raw, initial,
                (value, ok, fail) -> owner.request("files.write", json("workspace", selectedWorkspace, "path", path,
                        "text", value, "version", version, "confirm", true), result -> {
                    ok.run();
                    if (tab == 1 && selectedWorkspace.equals(workspace)) readFile(path);
                }, fail),
                (question, content, bytes) -> askFile.ask(name(path), question, content, bytes),
                (action, text, row, col, ok, fail) -> owner.request("lsp." + action, json("workspace", selectedWorkspace,
                        "path", path, "text", text, "line", row, "character", col), ok, fail),
                (target, row, col, ready) -> owner.request("files.read", json("workspace", selectedWorkspace,
                        "path", target), result -> {
                    if (!selectedWorkspace.equals(workspace)) return;
                    if (!result.optBoolean("editable")) {
                        owner.toast(localized(R.string.lsp_unavailable));
                        return;
                    }
                    String targetRaw = result.optString("text"), targetVersion = result.optString("version");
                    String targetKey = selectedWorkspace + "|" + target;
                    String[] targetDraft = editorDrafts.get(targetKey);
                    Runnable open = () -> {
                        ready.run();
                        if (tab == 1) {
                            filePath = target;
                            fileDraft = "";
                            showFile(target, result);
                        }
                        openEditor(target, targetRaw, targetVersion, selectedWorkspace, targetKey,
                                targetDraft == null ? targetRaw : targetDraft[1], row, col);
                    };
                    if (targetDraft != null && !targetVersion.equals(targetDraft[0]))
                        ui.confirm(localized(R.string.editor_draft_conflict), localized(R.string.editor_draft_conflict_detail),
                                localized(R.string.editor_use_draft), open);
                    else open.run();
                }, owner::toast),
                value -> {
                    if (raw.equals(value)) editorDrafts.remove(key);
                    else {
                        editorDrafts.put(key, new String[]{version, value});
                        if (editorDrafts.size() > 12) editorDrafts.remove(editorDrafts.keySet().iterator().next());
                    }
                });
        editor.show();
        if (line >= 0) editor.jumpTo(line, column);
    }

    private boolean previewable(JSONObject entry) {
        return !entry.optString("preview_mime").isEmpty();
    }

    private void fileActions(JSONObject entry) {
        String path = entry.optString("path");
        String label = entry.optString("name");
        boolean folder = "directory".equals(entry.optString("kind"));
        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        java.util.ArrayList<Runnable> actions = new java.util.ArrayList<>();
        if (!folder) {
            boolean preview = previewable(entry);
            labels.add(localized(preview ? R.string.preview : R.string.open));
            actions.add(() -> { if (preview) previewFile(path); else readFile(path); });
        }
        labels.add(localized(R.string.rename));
        actions.add(() -> ui.ask(localized(R.string.rename), localized(R.string.file_new_name), label, false,
                value -> {
                    if (!value.trim().equals(label)) changeFile("files.rename", path, "name", value.trim());
                }));
        labels.add(localized(R.string.file_move));
        actions.add(() -> ui.ask(localized(R.string.file_move), localized(R.string.file_destination), projectRelative(path), false,
                value -> {
                    String destination = value.trim();
                    if (!directory.isEmpty() && !destination.isEmpty()) destination = directory + "/" + destination;
                    changeFile("files.move", path, "destination", destination);
                }));
        labels.add(localized(R.string.file_trash));
        actions.add(() -> ui.confirm(localized(R.string.file_trash), label, localized(R.string.file_trash),
                () -> changeFile("files.trash", path, "", "")));
        ui.choose(label, labels.toArray(new String[0]), index -> actions.get(index).run());
    }

    private void changeFile(String action, String path, String key, String value) {
        String selectedWorkspace = workspace;
        String selectedDirectory = directory;
        JSONObject input = json("workspace", selectedWorkspace, "path", path, "confirm", true);
        if (!key.isEmpty()) put(input, key, value);
        owner.request(action, input, result -> {
            if (!workspace.equals(selectedWorkspace) || !directory.equals(selectedDirectory) || tab != 1) return;
            JSONObject entry = result.optJSONObject("entry");
            String replacement = action.equals("files.trash") ? "" : (entry == null ? result.optString("path") : entry.optString("path"));
            String draftKey = selectedWorkspace + "|" + path;
            for (String old : new ArrayList<>(editorDrafts.keySet())) {
                if (!old.equals(draftKey) && !old.startsWith(draftKey + "/")) continue;
                String[] draft = editorDrafts.remove(old);
                if (!replacement.isEmpty())
                    editorDrafts.put(selectedWorkspace + "|" + replacement + old.substring(draftKey.length()), draft);
            }
            if (filePath.equals(path) || filePath.startsWith(path + "/")) {
                String selected = filePath;
                filePath = "";
                fileDraft = "";
                filePreview.removeAllViews();
                if (!replacement.isEmpty()) readFile(replacement + selected.substring(path.length()));
            }
            loadFiles();
            if (action.equals("files.trash")) {
                String id = result.optString("id");
                if (!id.isEmpty()) ui.confirm(localized(R.string.file_trashed), name(path), localized(R.string.undo),
                        () -> owner.request("files.restore", json("workspace", selectedWorkspace, "id", id, "confirm", true),
                                restored -> {
                                    if (workspace.equals(selectedWorkspace) && tab == 1) loadFiles();
                                }));
            }
        });
    }

    private void previewFile(String path) {
        owner.request("workspace.preview.file", json("workspace", workspace, "path", path, "root", directory), result -> {
            Uri address = Uri.parse(result.optString("url"));
            if (!"http".equals(address.getScheme()) || !"127.0.0.1".equals(address.getHost())) return;
            if ("application/pdf".equals(result.optString("mime"))) {
                OrbitPreviewPdf.show(ui, address, name(path), this::pickAnotherPreview);
            } else {
                showWebPreview(address, name(path));
            }
        });
    }

    private void pickAnotherPreview(OrbitAssistantSheet previous) {
        String selectedWorkspace = workspace;
        String projectRoot = directory;
        if (selectedWorkspace.isEmpty()) return;
        ScrollView scroll = ui.scroll();
        LinearLayout content = ui.column();
        scroll.addView(content);
        OrbitAssistantSheet picker = new OrbitAssistantSheet.Builder(ui)
                .setTitle(localized(R.string.preview_choose_file)).setView(scroll)
                .setNegativeButton(localized(R.string.cancel), null).show();
        showPreviewFolder(picker, content, selectedWorkspace, projectRoot, projectRoot, path -> {
            if (!workspace.equals(selectedWorkspace) || !directory.equals(projectRoot)) return;
            picker.dismiss();
            if (previous != null) previous.dismiss();
            previewFile(path);
        });
    }

    private void showPreviewFolder(OrbitAssistantSheet picker, LinearLayout content, String scope,
                                   String root, String folder, Consumer<String> open) {
        content.removeAllViews();
        if (!folder.equals(root)) {
            int separator = folder.lastIndexOf('/');
            String parent = separator < 0 ? "" : folder.substring(0, separator);
            ui.add(content, ui.pill(localized(R.string.preview_parent_folder), "arrow_left", false,
                    () -> showPreviewFolder(picker, content, scope, root, parent, open)), MATCH, 37);
            ui.gap(content, 7);
        }
        TextView status = ui.text(localized(R.string.preview_loading), 12, MUTED);
        ui.add(content, status, MATCH, WRAP);
        owner.request("files.list", json("workspace", scope, "path", folder, "limit", 500), result -> {
            if (!picker.isShowing() || status.getParent() != content) return;
            content.removeView(status);
            JSONArray entries = items(result, "entries");
            int visible = 0;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) continue;
                String path = entry.optString("path");
                boolean isFolder = "directory".equals(entry.optString("kind"));
                if (!isFolder && !previewable(entry)) continue;
                Runnable action = isFolder ? () -> showPreviewFolder(picker, content, scope, root, path, open)
                        : () -> open.accept(path);
                ui.add(content, ui.pill(entry.optString("name"), isFolder ? "folder" : "play", false, action), MATCH, 40);
                ui.gap(content, 5);
                visible++;
            }
            if (visible == 0) {
                ui.add(content, ui.text(localized(R.string.preview_no_files), 13, MUTED), MATCH, WRAP);
            }
        }, status::setText);
    }

    View diffView(String diff, int height) { return new OrbitDiffView(ui, diff).content(height); }

    private View code(String raw, int maxHeight) {
        ScrollView view = new ScrollView(owner.activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int size = View.MeasureSpec.getSize(heightSpec);
                int limit = ui.dp(maxHeight);
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(size == 0 ? limit : Math.min(size, limit), View.MeasureSpec.AT_MOST));
            }
        };
        view.setBackground(ui.background(TERMINAL, 4, BORDER));
        HorizontalScrollView horizontal = new HorizontalScrollView(owner.activity);
        TextView value = monospaced("", 11);
        value.setHorizontallyScrolling(true);
        value.setTextIsSelectable(true);
        ui.padding(value, 8, 7);
        SpannableStringBuilder lines = new SpannableStringBuilder();
        String[] source = raw.split("\n", -1);
        for (int i = 0; i < source.length && i < 4000; i++) {
            String line = source[i];
            int start = lines.length();
            String number = Integer.toString(i + 1);
            for (int space = number.length(); space < 4; space++) lines.append(' ');
            lines.append(number).append("  ");
            lines.setSpan(new ForegroundColorSpan(FAINT), start, lines.length(), 0);
            lines.append(line).append("\n");
        }
        value.setText(lines);
        horizontal.addView(value);
        view.addView(horizontal);
        return view;
    }

    private TextView monospaced(String value, int size) {
        TextView text = ui.text(value, size, BODY);
        text.setTypeface(Typeface.MONOSPACE);
        text.setLineSpacing(ui.dp(2), 1);
        text.setGravity(Gravity.TOP);
        return text;
    }

    void showProcess(JSONObject process) {
        String id = process.optString("id");
        if (id.isEmpty()) return;
        sessions.put(id, process);
        if (id.equals(activeProcess)) return;
        activeProcess = id;
        clearTerminal();
        String status = process.optString("status", process.optString("state"));
        terminalActive = status.equals("running") || status.equals("paused") || status.equals("stopping");
        if (tab == 2) draw();
    }

    private void clearTerminal() {
        cursor = "0";
        terminalLog.setLength(0);
        terminalActive = false;
    }

    private JSONObject currentProcess() {
        JSONObject current = sessions.get(activeProcess);
        return current == null ? new JSONObject() : current;
    }

    private void terminal() {
        LinearLayout toolbar = ui.row();
        terminalLabel = ui.pill(localized(R.string.sessions), "terminal", false, this::pickSession);
        terminalLabel.setMaxLines(1);
        terminalLabel.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.flex(toolbar, terminalLabel);
        ui.gap(toolbar, 6);
        ui.add(toolbar, ui.iconButton("plus", localized(R.string.new_session), 17, this::newTerminal), 32, 31);
        ui.gap(toolbar, 6);
        stop = ui.pill(localized(R.string.stop), "stop", false, this::stopProcess);
        ui.add(toolbar, stop, WRAP, 31);
        ui.add(surface, toolbar, MATCH, 34);
        ui.gap(surface, 6);
        terminalViewport = ui.scroll();
        terminalViewport.setBackground(ui.background(TERMINAL, 8, BORDER));
        terminalOutput = monospaced(terminalLog.toString(), 12);
        terminalOutput.setTextIsSelectable(true);
        ui.padding(terminalOutput, 10, 10);
        terminalViewport.addView(terminalOutput);
        ui.flex(surface, terminalViewport);
        LinearLayout actions = ui.row();
        previewButton = ui.pill(localized(R.string.see_preview), null, true, this::showPreview);
        actions.addView(previewButton, new LinearLayout.LayoutParams(0, ui.dp(34), 1));
        ui.gap(actions, 7);
        actions.addView(ui.pill(localized(R.string.copy_output), "copy", false, () -> clipboard(localized(R.string.terminal_exit), terminalLog.toString())),
                new LinearLayout.LayoutParams(0, ui.dp(34), 1));
        ui.gap(surface, 7);
        ui.add(surface, actions, MATCH, 34);
        ui.gap(surface, 7);
        surface.addView(ui.line(), new LinearLayout.LayoutParams(MATCH, 1));
        LinearLayout shortcuts = ui.row();
        String[] keys = {"Ctrl+C", "Tab", "↑", "↓", localized(R.string.clear)};
        Runnable[] callbacks = {this::interrupt, () -> input("\t", false),
                () -> history(-1), () -> history(1), this::clearOutput};
        for (int i = 0; i < keys.length; i++) {
            if (i > 0) ui.gap(shortcuts, 5);
            ui.add(shortcuts, ui.pill(keys[i], null, false, callbacks[i]), WRAP, 25);
        }
        ui.add(surface, shortcuts, MATCH, 34);
        LinearLayout dock = ui.row();
        ui.padding(dock, 6, 3);
        dock.setBackground(ui.background(ITEM, 8, BORDER));
        command = compactField("$ Digitar comando...", terminalDrafts.getOrDefault(activeProcess, ""));
        command.setTypeface(Typeface.MONOSPACE);
        command.setOnFocusChangeListener(null);
        command.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        command.setImeOptions(EditorInfo.IME_ACTION_SEND);
        watch(command, value -> terminalDrafts.put(activeProcess, value));
        ui.flex(dock, command);
        terminalSend = ui.pill("→", null, true, this::sendCommand);
        ui.add(dock, terminalSend, 35, 31);
        ui.add(surface, dock, MATCH, 40);
        command.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            sendCommand();
            return true;
        });
        terminalControls();
        if (!activeProcess.isEmpty()) poll(activeProcess, revision);
        else refreshSessions(false);
    }

    private void newTerminal() {
        if (workspace.isEmpty()) { chooseFolder.run(); return; }
        ui.ask(localized(R.string.new_session), localized(R.string.session_name), "Terminal", false, name -> start("workspace.terminal.start",
                put(scoped(directory), "name", name)));
    }

    private void pickSession() { refreshSessions(true); }

    private void refreshSessions(boolean choose) {
        if (workspace.isEmpty()) return;
        int page = revision;
        owner.request("workspace.terminal.list", json("workspace", workspace), result -> {
            if (revision != page || tab != 2) return;
            JSONArray list = items(result, "processes");
            for (int i = 0; i < list.length(); i++) {
                JSONObject process = list.optJSONObject(i);
                if (process == null || process.optString("kind").equals("download")) continue;
                String cwd = process.optString("path");
                if (!directory.isEmpty() && !cwd.equals(directory) && !cwd.startsWith(directory + "/")) continue;
                sessions.put(process.optString("id"), process);
            }
            if (!choose) {
                if (activeProcess.isEmpty() && !sessions.isEmpty()) showProcess(sessions.values().iterator().next());
                return;
            }
            ArrayList<JSONObject> choices = new ArrayList<>(sessions.values());
            ArrayList<String> labels = new ArrayList<>();
            for (JSONObject process : choices) labels.add(sessionTitle(process));
            labels.add(localized(R.string.new_session_2));
            ui.choose(localized(R.string.terminal_sessions), labels.toArray(new String[0]), index -> {
                if (index == choices.size()) newTerminal();
                else showProcess(choices.get(index));
            });
        }, error -> { if (revision == page && choose) owner.toast(error); });
    }

    private String sessionTitle(JSONObject process) {
        String label = process.optString("name", "Terminal");
        int end = 0;
        for (int count = 0; end < label.length() && count < 72; count++) {
            int cp = label.codePointAt(end);
            if (cp == '\n' || cp == '\r') break;
            end += Character.charCount(cp);
        }
        if (end < label.length()) label = label.substring(0, end).trim() + "…";
        String kind = process.optString("kind");
        if (kind.equals("terminal")) label = "● sh · " + label;
        return label;
    }

    private void terminalControls() {
        JSONObject process = currentProcess();
        terminalLabel.setText(activeProcess.isEmpty() ? localized(R.string.sessions) : sessionTitle(process));
        stop.setEnabled(terminalActive);
        stop.setAlpha(terminalActive ? 1 : .5f);
        boolean interactive = acceptsTerminalInput(process) && (terminalActive || finishedCode(process));
        command.setEnabled(interactive);
        boolean canSend = interactive && !activeProcess.equals(sendingTerminalInput);
        terminalSend.setEnabled(canSend);
        terminalSend.setAlpha(canSend ? 1 : .5f);
        boolean hasPreview = process.optBoolean("preview_ready") || !previewProcess.isEmpty();
        previewButton.setEnabled(hasPreview);
        previewButton.setAlpha(hasPreview ? 1 : .5f);
    }

    private boolean acceptsTerminalInput(JSONObject process) {
        String kind = process.optString("kind");
        return process.optBoolean("accepts_input", kind.equals("terminal") || kind.equals("build"));
    }

    private boolean finishedCode(JSONObject process) {
        if (!process.optString("kind").equals("run") || !process.optBoolean("accepts_input")) return false;
        switch (process.optString("status", process.optString("state"))) {
            case "succeeded":
            case "failed":
            case "canceled":
            case "interrupted":
                return true;
            default:
                return false;
        }
    }

    private boolean polling;
    private boolean pollRequested;

    private void poll(String id, int page) {
        if (!attached || tab != 2 || revision != page || id.isEmpty() || !id.equals(activeProcess)) return;
        if (polling) {
            pollRequested = true;
            return;
        }
        polling = true;
        owner.request("workspace.terminal.poll", json("id", id, "cursor", cursor), result -> {
            polling = false;
            if (pollRequested) {
                pollRequested = false;
                if (revision != page || !id.equals(activeProcess)) poll(activeProcess, revision);
            }
            if (revision != page || !id.equals(activeProcess)) return;
            JSONObject process = data(result, "process");
            sessions.put(id, process);
            terminalActive = !result.optBoolean("done");
            String out = result.optString("output");
            if (!out.isEmpty()) {
                boolean close = !terminalViewport.canScrollVertically(1);
                terminalLog.append(TERMINAL_STYLE.matcher(out).replaceAll("").replace("\r\n", "\n"));
                if (terminalLog.length() > 110000) terminalLog.delete(0, terminalLog.length() - 110000);
                terminalOutput.setText(terminalLog);
                if (close) terminalViewport.post(() -> terminalViewport.scrollTo(0, terminalOutput.getHeight()));
            }
            cursor = result.optString("cursor", cursor);
            updatePreview(process);
            terminalControls();
            if (terminalActive || !out.isEmpty()) handler.postDelayed(() -> poll(id, page), terminalActive ? 650 : 40);
        }, error -> {
            polling = false;
            if (revision != page || !id.equals(activeProcess)) {
                boolean pending = pollRequested;
                pollRequested = false;
                if (pending) poll(activeProcess, revision);
                return;
            }
            terminalActive = false;
            terminalControls();
            if (terminalLog.length() == 0) terminalOutput.setText(error);
            handler.postDelayed(() -> poll(id, page), 2000);
        });
    }

    private void clearOutput() {
        terminalLog.setLength(0);
        terminalOutput.setText("");
    }

    private void stopProcess() {
        String id = activeProcess;
        if (!terminalActive) return;
        ui.confirm(localized(R.string.stop_session), localized(R.string.ui_end) + currentProcess().optString("name", localized(R.string.the_session)) + "?", localized(R.string.stop),
                () -> owner.request("workspace.terminal.stop", json("id", id), result -> {
                    if (tab == 2 && activeProcess.equals(id)) poll(id, revision);
                }));
    }

    private void interrupt() {
        if (!terminalActive || activeProcess.isEmpty()) return;
        if (acceptsTerminalInput(currentProcess())) input("\u0003", false);
        else owner.request("workspace.terminal.interrupt", json("id", activeProcess), result -> { });
    }

    private void input(String value, boolean enter) {
        if (!terminalActive || activeProcess.isEmpty() || !acceptsTerminalInput(currentProcess())) return;
        owner.request("workspace.terminal.input", json("id", activeProcess, "input", value, "enter", enter), result -> { });
    }

    private void sendCommand() {
        String id = activeProcess;
        if (id.isEmpty() || !command.isEnabled() || !sendingTerminalInput.isEmpty()) return;
        String value = text(command);
        JSONObject process = currentProcess();
        boolean openShell = !terminalActive && finishedCode(process);
        if (openShell && value.trim().isEmpty()) return;
        sendingTerminalInput = id;
        terminalControls();
        String action = openShell ? "workspace.terminal.start" : "workspace.terminal.input";
        JSONObject payload = openShell
                ? json("workspace", process.optString("workspace", workspace), "after_code_id", id, "input", value)
                : json("id", id, "input", value, "enter", true);
        owner.request(action, payload, result -> {
            sendingTerminalInput = "";
            if (tab == 2) terminalControls();
            if (!id.equals(activeProcess) || tab != 2) return;
            if (!value.isEmpty()) {
                terminalHistory.add(value);
                if (terminalHistory.size() > 60) terminalHistory.remove(0);
                selectedHistory = terminalHistory.size();
            }
            if (text(command).equals(value)) command.setText("");
            if (openShell) showProcess(data(result, "process"));
        }, error -> {
            sendingTerminalInput = "";
            if (tab == 2) terminalControls();
            owner.toast(error);
        });
    }

    private void history(int direction) {
        if (command == null || !command.isEnabled() || terminalHistory.isEmpty()) return;
        selectedHistory = Math.max(0, Math.min(terminalHistory.size(), selectedHistory + direction));
        command.setText(selectedHistory == terminalHistory.size() ? "" : terminalHistory.get(selectedHistory));
        command.setSelection(command.length());
    }

    private void start(String action, JSONObject payload) {
        String selectedWorkspace = workspace;
        String selectedDirectory = directory;
        owner.request(action, payload, result -> {
            if (!workspace.equals(selectedWorkspace) || !directory.equals(selectedDirectory)) {
                owner.toast(localized(R.string.process_started_in_the_selected_folder));
                return;
            }
            JSONObject process = data(result, "process");
            updatePreview(process);
            owner.openTerminal(process);
        });
    }

    void runMenu() {
        if (workspace.isEmpty()) { chooseFolder.run(); return; }
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Runnable> actions = new ArrayList<>();
        if (!previewProcess.isEmpty()) {
            labels.add(localized(R.string.see_preview));
            actions.add(this::showPreview);
        }
        labels.add(localized(R.string.preview_choose_file));
        actions.add(() -> pickAnotherPreview(null));
        labels.add(localized(R.string.start_preview_server));
        actions.add(() -> runForm("run", localized(R.string.start_preview_server)));
        labels.add(localized(R.string.ui_run_tests));
        actions.add(() -> runForm("test", localized(R.string.ui_run_tests)));
        labels.add(localized(R.string.compile_project));
        actions.add(() -> runForm("build", localized(R.string.compile_project)));
        ui.choose(localized(R.string.run_project), labels.toArray(new String[0]), index -> actions.get(index).run());
    }

    private void runForm(String kind, String title) {
        boolean server = "run".equals(kind);
        String scope = workspace;
        String root = directory;
        LinearLayout form = ui.column();
        TextView recipe = ui.text(localized(R.string.project_detecting_command), 12, MUTED);
        ui.add(form, recipe, MATCH, WRAP);
        ui.gap(form, 8);
        EditText shell = ui.field(localized(R.string.project_command), "", false);
        ui.add(form, shell, MATCH, WRAP);
        EditText port = ui.field(localized(R.string.ui_local_port_optional), "", false);
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        if (server) {
            ui.gap(form, 8);
            ui.add(form, port, MATCH, WRAP);
        }
        JSONObject payload = put(scoped(root), "confirm", true);
        final JSONObject[] staticRecipe = {new JSONObject()};
        OrbitAssistantSheet dialog = new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(form)
                .setNegativeButton(localized(R.string.cancel), null).setPositiveButton(localized(R.string.ui_run), null).create();
        dialog.setOnShowListener(visible -> dialog.getButton(-1).setOnClickListener(view -> {
            String command = text(shell).trim();
            if (command.isEmpty()) { shell.setError(localized(R.string.enter_the_command)); return; }
            int number = 0;
            if (server && !text(port).trim().isEmpty()) {
                try { number = Integer.parseInt(text(port).trim()); }
                catch (NumberFormatException ignored) { }
                if (number < 1024 || number > 65535) {
                    port.setError(localized(R.string.enter_a_port_from_1024_to_65535));
                    return;
                }
            }
            dialog.dismiss();
            if (!workspace.equals(scope) || !directory.equals(root)) return;
            String previewPath = staticRecipe[0].optString("preview_path");
            if (server && !previewPath.isEmpty() && command.equals(staticRecipe[0].optString("command"))
                    && (number == 0 || number == staticRecipe[0].optInt("port"))) {
                previewFile(root.isEmpty() ? previewPath : root + "/" + previewPath);
                return;
            }
            if (number > 0) put(payload, "port", number);
            start("workspace." + kind + ".start", put(put(payload, "name", title), "command", command));
        }));
        dialog.show();
        owner.request("workspace.recipe.suggest", scoped(root), result -> {
            if (!dialog.isShowing()) return;
            JSONObject recipeData = data(data(result, "recipes"), kind);
            String command = recipeData.optString("command");
            if (command.isEmpty()) {
                recipe.setText(localized(R.string.project_no_command_detected));
                return;
            }
            if (recipeData.optBoolean("static")) staticRecipe[0] = recipeData;
            recipe.setText((recipeData.optBoolean("available") ? localized(R.string.project_detected)
                    : localized(R.string.project_tool_missing)) + " · " + recipeData.optString("source"));
            if (text(shell).isEmpty()) shell.setText(command);
            if (server && text(port).isEmpty() && recipeData.optInt("port") > 0) port.setText(recipeData.optString("port"));
        }, recipe::setText);
    }

    private void discoverPreview() {
        if (workspace.isEmpty()) return;
        String scope = workspace;
        String root = directory;
        owner.request("workspace.terminal.list", json("workspace", scope), result -> {
            if (!workspace.equals(scope) || !directory.equals(root)) return;
            JSONArray processes = items(result, "processes");
            for (int i = 0; i < processes.length(); i++) {
                JSONObject process = processes.optJSONObject(i);
                if (process == null) continue;
                String cwd = process.optString("path");
                if (!directory.isEmpty() && !cwd.equals(directory) && !cwd.startsWith(directory + "/")) continue;
                if (process.optBoolean("preview_ready")) {
                    updatePreview(process);
                    break;
                }
            }
        }, error -> { });
    }

    private void updatePreview(JSONObject process) {
        String id = process.optString("id");
        if (id.isEmpty() || process.optInt("port") <= 0) return;
        sessions.put(id, process);
        if (process.optBoolean("preview_ready")) previewProcess = id;
        else if (id.equals(previewProcess)) previewProcess = "";
        previewStatus.accept(!previewProcess.isEmpty());
    }

    private void showPreview() {
        JSONObject process = currentProcess();
        if (!process.optBoolean("preview_ready") && sessions.get(previewProcess) != null) process = sessions.get(previewProcess);
        int port = process.optInt("port");
        if (!process.optBoolean("preview_ready")) return;
        openPreview(port, "/", null);
    }

    void openPreviewLink(Uri link) {
        int port = link.getPort();
        if (port < 1024 || port > 65535) {
            owner.toast(localized(R.string.enter_a_local_port_from_1024_to));
            return;
        }
        String path = link.getEncodedPath();
        if (path == null || path.isEmpty()) path = "/";
        if (link.getEncodedQuery() != null) path += "?" + link.getEncodedQuery();
        openPreview(port, path, link.getEncodedFragment());
    }

    private void openPreview(int port, String path, String fragment) {
        if (port <= 0 || previewPending) return;
        previewPending = true;
        owner.request("chat.preview", json("port", port, "path", path), result -> {
            previewPending = false;
            Uri address = Uri.parse(result.optString("url"));
            if (!result.optBoolean("reachable") || !"http".equals(address.getScheme()) || !"127.0.0.1".equals(address.getHost())) {
                owner.toast(localized(R.string.the_preview_is_not_yet_accessible_on) + port + ".");
                discoverPreview();
                return;
            }
            showWebPreview(fragment == null ? address : address.buildUpon().encodedFragment(fragment).build(),
                    localized(R.string.local_preview));
        }, error -> { previewPending = false; owner.toast(error); });
    }

    private void showWebPreview(Uri address, String title) {
        WebView web = new WebView(owner.activity);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setBuiltInZoomControls(true);
        web.getSettings().setDisplayZoomControls(false);
        web.getSettings().setMediaPlaybackRequiresUserGesture(true);
        LinearLayout panel = ui.column();
        LinearLayout navigation = ui.row();
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        TextView addressBar = ui.text("", 11, MUTED);
        ui.single(addressBar);
        ui.flex(navigation, addressBar);
        ui.add(navigation, smallIcon("arrow_left", localized(R.string.back), () -> {
            if (web.canGoBack()) web.goBack();
        }), 34, 38);
        ui.add(navigation, smallIcon("sync", localized(R.string.refresh), web::reload), 34, 38);
        ui.add(panel, navigation, MATCH, 38);
        TextView loading = ui.text(localized(R.string.preview_loading), 12, MUTED);
        ui.add(panel, loading, MATCH, WRAP);
        FrameLayout viewport = new FrameLayout(owner.activity);
        viewport.setBackground(ui.background(TERMINAL, 12, BORDER));
        viewport.setClipToOutline(true);
        viewport.addView(web, new FrameLayout.LayoutParams(MATCH, MATCH));
        int height = owner.activity.getResources().getConfiguration().screenHeightDp;
        ui.add(panel, viewport, MATCH, Math.max(190, (int) (height * .64)));
        LinearLayout controls = ui.row();
        ui.add(panel, controls, MATCH, 43);
        OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui).setTitle(title).setView(panel).show();
        if (!workspace.isEmpty()) {
            View choose = smallIcon("folder", localized(R.string.preview_choose_file), () -> pickAnotherPreview(sheet));
            choose.setTooltipText(localized(R.string.preview_choose_file));
            ui.add(navigation, choose, 34, 38);
        }
        ui.add(controls, ui.pill(localized(R.string.send_print_to_agent), "capture", true,
                () -> capturePreview(sheet, viewport, web)), WRAP, 35);
        ui.gap(controls, 6);
        TextView desktop = ui.pill(localized(R.string.preview_desktop), "device", false, () -> {});
        desktop.setOnClickListener(view -> {
            boolean active = !web.getSettings().getUseWideViewPort();
            web.getSettings().setUseWideViewPort(active);
            web.getSettings().setLoadWithOverviewMode(active);
            desktop.setText(localized(active ? R.string.preview_mobile : R.string.preview_desktop));
            web.reload();
        });
        ui.add(controls, desktop, WRAP, 35);
        final boolean[] failed = {false};
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                Uri url = request.getUrl();
                return !address.getScheme().equals(url.getScheme()) || !address.getHost().equals(url.getHost())
                        || address.getPort() != url.getPort();
            }

            @Override public void onPageStarted(WebView view, String target, android.graphics.Bitmap favicon) {
                failed[0] = false;
                Uri page = Uri.parse(target);
                String path = page.getPath();
                addressBar.setText("localhost:" + page.getPort()
                        + (path == null || path.equals("/_orbita_preview") ? "/" : path));
                loading.setVisibility(View.VISIBLE);
                loading.setText(localized(R.string.preview_loading));
            }

            @Override public void onPageFinished(WebView view, String target) {
                if (!failed[0]) loading.setVisibility(View.GONE);
            }

            @Override public void onReceivedError(WebView view, android.webkit.WebResourceRequest request,
                    android.webkit.WebResourceError error) {
                if (request.isForMainFrame()) {
                    failed[0] = true;
                    loading.setVisibility(View.VISIBLE);
                    loading.setText(error.getDescription());
                }
            }

            @Override public void onReceivedHttpError(WebView view, android.webkit.WebResourceRequest request,
                    android.webkit.WebResourceResponse error) {
                if (request.isForMainFrame()) {
                    failed[0] = true;
                    loading.setVisibility(View.VISIBLE);
                    loading.setText("HTTP " + error.getStatusCode());
                }
            }
        });
        sheet.setOnDismissListener(dialog -> {
            web.stopLoading();
            viewport.removeView(web);
            web.destroy();
        });
        web.loadUrl(address.toString());
    }

    private void capturePreview(OrbitAssistantSheet sheet, FrameLayout viewport, WebView web) {
        if (!sheet.isShowing() || web.getWidth() < 1 || web.getHeight() < 1 || viewport.getChildCount() > 1) return;
        int[] position = new int[2];
        web.getLocationInWindow(position);
        android.graphics.Rect source = new android.graphics.Rect(position[0], position[1],
                position[0] + web.getWidth(), position[1] + web.getHeight());
        float scale = Math.min(1f, 1440f / Math.max(web.getWidth(), web.getHeight()));
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(
                Math.max(1, Math.round(web.getWidth() * scale)), Math.max(1, Math.round(web.getHeight() * scale)),
                android.graphics.Bitmap.Config.ARGB_8888);
        View busy = new View(owner.activity);
        viewport.addView(busy, new FrameLayout.LayoutParams(MATCH, MATCH));
        android.view.PixelCopy.OnPixelCopyFinishedListener received = result -> {
            if (!sheet.isShowing()) { bitmap.recycle(); return; }
            if (result != android.view.PixelCopy.SUCCESS) {
                android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
                canvas.scale(scale, scale);
                web.draw(canvas);
            }
            if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                sheet.dismiss();
                owner.attachPreview(bitmap);
                return;
            }
            ImageView preview = new ImageView(owner.activity);
            preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
            preview.setImageBitmap(bitmap);
            viewport.addView(preview, new FrameLayout.LayoutParams(MATCH, MATCH));
            busy.bringToFront();
            busy.setBackgroundColor(TEXT);
            busy.setAlpha(.72f);
            busy.animate().alpha(0).setDuration(120).start();
            preview.animate().scaleX(.2f).scaleY(.2f).translationY(viewport.getHeight() * .46f)
                    .alpha(.45f).setDuration(240).setInterpolator(OrbitAssistantViewVisual.EASE_OUT).withEndAction(() -> {
                        if (!sheet.isShowing()) { bitmap.recycle(); return; }
                        sheet.dismiss();
                        owner.attachPreview(bitmap);
                    }).start();
        };
        try {
            android.view.PixelCopy.request(sheet.getWindow(), source, bitmap, received, handler);
        } catch (IllegalArgumentException error) {
            received.onPixelCopyFinished(android.view.PixelCopy.ERROR_SOURCE_INVALID);
        }
    }

    private void git() {
        int page = revision;
        TextView state = ui.text(localized(R.string.loading_git), 12, MUTED);
        ui.add(surface, state, MATCH, 43);
        owner.request("workspace.git.status", put(scoped(directory), "summary", true), result -> {
            if (page != revision || tab != 3) return;
            surface.removeAllViews();
            renderGit(result);
        }, error -> {
            if (page != revision || tab != 3) return;
            state.setText(error);
            ui.add(surface, ui.pill(localized(R.string.refresh), "sync", false, this::draw), WRAP, 32);
        });
    }

    private void renderGit(JSONObject result) {
        JSONArray changes = items(result, "changes");
        LinearLayout toolbar = ui.row();
        String branch = result.optString("branch", "");
        if (branch.isEmpty()) branch = "Branch";
        ui.add(toolbar, ui.pill(branch + "  ⌄", "git", false, this::branches), WRAP, 32);
        ui.gap(toolbar, 7);
        ui.flex(toolbar, ui.text(changes.length() + localized(R.string.changes), 11, MUTED));
        ui.add(toolbar, ui.pill("Pull", "download", false, () -> sync("pull")), WRAP, 32);
        ui.gap(toolbar, 6);
        ui.add(toolbar, ui.pill("Push", "share", false, () -> sync("push")), WRAP, 32);
        ui.add(surface, toolbar, MATCH, 40);
        ScrollView scroll = ui.scroll();
        LinearLayout content = ui.column();
        scroll.addView(content);
        ui.flex(surface, scroll);
        int staged = 0;
        LinearLayout files = gitCard(content, localized(R.string.changes_2));
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i);
            if (change != null) {
                if (gitFile(files, change)) staged++;
                if (i < 9) ui.reveal(files.getChildAt(files.getChildCount() - 1), 6, i * 40);
            }
        }
        if (changes.length() == 0) ui.add(files, ui.text(localized(R.string.no_changes), 12, MUTED), MATCH, 34);
        LinearLayout commit = gitCard(content, "Commit");
        LinearLayout input = ui.row();
        EditText message = compactField(localized(R.string.commit_message), commitDraft);
        watch(message, value -> commitDraft = value);
        ui.flex(input, message);
        ui.gap(input, 5);
        ui.add(input, smallIcon("wand", localized(R.string.generate_commit_message_with_ai), () -> suggestCommit(message)), 34, 34);
        ui.add(commit, input, MATCH, 36);
        ui.gap(commit, 7);
        TextView submit = ui.pill(localized(R.string.ui_commit) + staged + (staged == 1 ? localized(R.string.file) : localized(R.string.files)), null, true,
                () -> commit(changes, text(message)));
        ui.add(commit, submit, MATCH, 37);
        submit.setEnabled(staged > 0);
        submit.setAlpha(staged > 0 ? 1 : .5f);
        LinearLayout history = gitCard(content, localized(R.string.latest_commits));
        JSONArray commits = items(result, "commits");
        for (int i = 0; i < commits.length(); i++) {
            JSONObject entry = commits.optJSONObject(i);
            if (entry == null) continue;
            LinearLayout row = ui.row();
            ui.add(row, ui.text("●", 10, TEXT), 18, 31);
            TextView hash = monospaced(entry.optString("id"), 11);
            hash.setGravity(Gravity.CENTER_VERTICAL);
            ui.add(row, hash, WRAP, 31);
            ui.gap(row, 7);
            TextView summary = ui.text(entry.optString("message"), 12, BODY);
            ui.single(summary);
            ui.flex(row, summary);
            ui.gap(row, 7);
            ui.add(row, ui.text(ui.ago(entry.optLong("time")), 10, MUTED), WRAP, 31);
            ui.add(history, row, MATCH, 32);
        }
        if (commits.length() == 0) ui.add(history, ui.text(localized(R.string.no_commits), 12, MUTED), MATCH, 34);
    }

    private LinearLayout gitCard(LinearLayout parent, String title) {
        LinearLayout card = ui.boxed(9);
        ui.add(card, ui.title(title, 15), MATCH, 32);
        card.addView(ui.line(), new LinearLayout.LayoutParams(MATCH, 1));
        ui.gap(card, 4);
        ui.add(parent, card, MATCH, WRAP);
        ui.gap(parent, 10);
        return card;
    }

    private boolean gitFile(LinearLayout card, JSONObject data) {
        String path = data.optString("path");
        String status = data.optString("status");
        boolean fresh = status.equals("??") || status.startsWith("A");
        boolean staged = isStaged(status);
        LinearLayout node = ui.column();
        LinearLayout row = ui.row();
        CheckBox check = new CheckBox(owner.activity);
        check.setButtonTintList(android.content.res.ColorStateList.valueOf(TEXT));
        check.setChecked(staged);
        check.setContentDescription(localized(R.string.stage) + path);
        ui.add(row, check, 37, 37);
        check.setOnClickListener(view -> {
            boolean stage = check.isChecked();
            check.setChecked(!stage);
            gitMutation("workspace.git.stage", put(put(put(scoped(directory), "file", path), "stage", stage), "confirm", true));
        });
        LinearLayout label = ui.row();
        TextView title = ui.text(projectRelative(path), 12, TEXT);
        ui.single(title);
        ui.flex(label, title);
        String stat = fresh ? localized(R.string.ui_new) : data.has("additions") ? "+" + data.optInt("additions") + "  −" + data.optInt("deletions") : status.trim();
        ui.add(label, ui.text(stat, 11, MUTED), WRAP, WRAP);
        View chevron = ui.icon("down", 14, TEXT);
        ui.add(label, chevron, 24, 31);
        ui.flex(row, label);
        LinearLayout details = ui.column();
        details.setVisibility(View.GONE);
        ui.clickable(label, 0, 6, 0, () -> {
            ui.expand(node);
            boolean expand = details.getVisibility() != View.VISIBLE;
            details.setVisibility(expand ? View.VISIBLE : View.GONE);
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) chevron.animate().rotation(expand ? 180 : 0).setDuration(200).start();
            else chevron.setRotation(expand ? 180 : 0);
            if (expand && details.getChildCount() == 0) loadGitDiff(details, path);
        });
        ui.add(node, row, MATCH, 39);
        ui.add(node, details, MATCH, WRAP);
        ui.add(card, node, MATCH, WRAP);
        return staged;
    }

    private void loadGitDiff(LinearLayout details, String path) {
        int page = revision;
        owner.request("workspace.git.diff", put(scoped(path), "combined", true), result -> {
            if (page != revision) return;
            String diff = result.optString("diff");
            ui.expand(details);
            View block = diff.isEmpty() ? ui.text(localized(R.string.no_textual_diff), 12, MUTED) : diffView(diff, 160);
            ui.expand(details);
            ui.add(details, block, MATCH, WRAP);
            ui.reveal(block, 5, 40);
        }, error -> { if (page == revision) owner.toast(error); });
    }

    private static boolean isStaged(String status) {
        return status.length() >= 2 && status.charAt(0) != ' ' && status.charAt(0) != '?' && status.indexOf('U') < 0;
    }

    private void gitMutation(String action, JSONObject payload) {
        if (gitBusy) return;
        gitBusy = true;
        int page = revision;
        owner.request(action, payload, result -> {
            gitBusy = false;
            if (action.equals("workspace.git.commit") && page == revision) commitDraft = "";
            if (page == revision && tab == 3) draw();
        }, error -> { gitBusy = false; owner.toast(error); });
    }

    private void sync(String operation) {
        String label = operation.equals("push") ? "Push" : "Pull";
        JSONObject payload = put(put(scoped(directory), "operation", operation), "confirm", true);
        ui.confirm(label, localized(R.string.sync_current_branch_with_configured_remote), label,
                () -> gitMutation("workspace.git.sync", payload));
    }

    private void branches() {
        JSONObject scope = scoped(directory);
        owner.request("workspace.git.branches", scope, result -> {
            JSONArray branches = items(result, "branches");
            String current = result.optString("current");
            String[] names = new String[branches.length() + 1];
            for (int i = 0; i < branches.length(); i++) names[i] = branches.optString(i);
            names[names.length - 1] = localized(R.string.new_branch);
            ui.choose("Branches", names, index -> {
                if (index == names.length - 1) {
                    ui.ask(localized(R.string.new_branch_2), localized(R.string.branch_name), "", false, value -> gitMutation("workspace.git.branch",
                            put(put(put(json("workspace", scope.optString("workspace"), "path", scope.optString("path")), "name", value),
                                    "checkout", true), "confirm", true)));
                } else if (!names[index].equals(current)) {
                    ui.confirm(localized(R.string.ui_switch_branch), names[index], localized(R.string.ui_switch), () -> gitMutation("workspace.git.checkout",
                            put(put(scope, "name", names[index]), "confirm", true)));
                }
            });
        });
    }

    private void commit(JSONArray changes, String message) {
        if (message.trim().isEmpty()) { owner.toast(localized(R.string.enter_the_commit_message)); return; }
        JSONArray paths = new JSONArray();
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i);
            if (change == null || !isStaged(change.optString("status"))) continue;
            paths.put(change.optString("path"));
            if (!change.isNull("original")) paths.put(change.optString("original"));
        }
        JSONObject payload = json("workspace", workspace, "directory", directory, "message", message.trim(),
                "paths", paths, "staged_only", true, "confirm", true);
        ui.confirm(localized(R.string.ui_commit_2), message.trim(), localized(R.string.ui_commit_2), () -> gitMutation("workspace.git.commit", payload));
    }

    private void suggestCommit(EditText message) {
        JSONObject scope = put(scoped(directory), "staged", true);
        ui.confirm(localized(R.string.generate_commit_message), localized(R.string.send_the_staged_diff_to_the_selected), localized(R.string.ui_generate), () -> {
            int page = revision;
            owner.request("workspace.git.diff", scope, result -> {
                if (page != revision) return;
                String diff = result.optString("diff");
                if (diff.isEmpty()) { owner.toast(localized(R.string.mark_at_least_one_file_to_send)); return; }
                String prompt = localized(R.string.just_write_a_short_commit_message_to)
                        + diff.substring(0, Math.min(14000, diff.length()));
                owner.host.stream("chat", json("text", prompt, "access", "off",
                        "request_id", java.util.UUID.randomUUID().toString()), new OrbitAssistantView.Stream() {
                    final StringBuilder reply = new StringBuilder();
                    @Override public void delta(String text) { if (text != null) reply.append(text); }
                    @Override public void success(JSONObject value) {
                        String session = value.optString("session_id");
                        if (!session.isEmpty()) owner.request("chat.archive", json("session_id", session), ignored -> { }, error -> { });
                        if (page != revision) return;
                        String suggestion = value.isNull("text") ? reply.toString() : value.optString("text", reply.toString());
                        if (!suggestion.trim().isEmpty()) message.setText(suggestion.trim().split("\\R", 2)[0]);
                        else owner.toast(localized(R.string.the_model_did_not_return_a_message));
                    }
                    @Override public void failure(String error) { if (page == revision) owner.toast(error); }
                });
            });
        });
    }
}
