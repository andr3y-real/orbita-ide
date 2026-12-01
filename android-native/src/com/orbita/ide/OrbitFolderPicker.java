package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantViewVisual.*;

final class OrbitFolderPicker {
    interface Requester {
        void request(String action, JSONObject payload, Consumer<JSONObject> ok, Consumer<String> fail);
    }

    private final OrbitAssistantViewVisual ui;
    private final Requester requester;
    private final List<String> recentPaths;
    private final BiConsumer<OrbitAssistantSheet, String> onSelect;
    private final Consumer<String> onToast;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private OrbitAssistantSheet sheet;
    private LinearLayout list;
    private ScrollView scroll;
    private EditText searchInput;
    private View clearSearch;
    private View moreFolders;
    private LinearLayout breadcrumbBar;
    private HorizontalScrollView breadcrumbScroll;
    private LinearLayout actionBar;

    private String currentPath = "";
    private String currentQuery = "";
    private int requestSeq = 0;
    private int loadedFolders;
    private Runnable pendingSearch;

    private OrbitFolderPicker(OrbitAssistantViewVisual ui, Requester requester, List<String> recentPaths,
                              BiConsumer<OrbitAssistantSheet, String> onSelect, Consumer<String> onToast) {
        this.ui = ui;
        this.requester = requester;
        this.recentPaths = recentPaths == null ? new ArrayList<>() : recentPaths;
        this.onSelect = onSelect;
        this.onToast = onToast;
    }

    static void show(OrbitAssistantViewVisual ui, Requester requester, List<String> recentPaths,
                     String initialPath, BiConsumer<OrbitAssistantSheet, String> onSelect, Consumer<String> onToast) {
        new OrbitFolderPicker(ui, requester, recentPaths, onSelect, onToast).open(initialPath == null ? "" : initialPath);
    }

    private void open(String initialPath) {
        currentPath = initialPath;
        LinearLayout root = ui.column();

        LinearLayout searchBox = ui.row();
        searchBox.setBackground(ui.background(ITEM, 12, BORDER));
        searchBox.setPadding(ui.dp(10), ui.dp(2), ui.dp(6), ui.dp(2));
        ui.add(searchBox, ui.icon("search", 16, MUTED), 22, 22);
        ui.gap(searchBox, 8);

        searchInput = ui.field(localized(R.string.search_folder), "", false);
        searchInput.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(200)});
        searchInput.setBackgroundColor(Color.TRANSPARENT);
        searchInput.setPadding(0, ui.dp(8), 0, ui.dp(8));
        searchInput.setOnFocusChangeListener((view, focused) ->
                searchBox.setBackground(ui.background(ITEM, 12, focused ? 0xff606060 : BORDER)));
        searchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        ui.flex(searchBox, searchInput);

        clearSearch = ui.iconButton("close", localized(R.string.clear_search), 15, () -> {
            searchInput.setText("");
            searchInput.requestFocus();
        });
        clearSearch.setVisibility(View.GONE);
        ui.add(searchBox, clearSearch, 36, 36);
        ui.add(root, searchBox, MATCH, WRAP);
        ui.gap(root, 8);

        breadcrumbBar = ui.row();
        breadcrumbScroll = new HorizontalScrollView(ui.activity);
        breadcrumbScroll.setHorizontalScrollBarEnabled(false);
        breadcrumbScroll.addView(breadcrumbBar);
        ui.add(root, breadcrumbScroll, MATCH, WRAP);
        ui.gap(root, 8);

        actionBar = ui.row();
        HorizontalScrollView actionScroll = new HorizontalScrollView(ui.activity);
        actionScroll.setHorizontalScrollBarEnabled(false);
        actionScroll.addView(actionBar);
        ui.add(root, actionScroll, MATCH, WRAP);

        int screenHeight = ui.activity.getResources().getDisplayMetrics().heightPixels;
        int listHeight = Math.min(ui.dp(420), Math.max(ui.dp(240), Math.round(screenHeight * 0.46f)));

        list = ui.column();
        scroll = ui.scroll();
        scroll.addView(list);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(MATCH, listHeight);
        scrollParams.topMargin = ui.dp(8);
        root.addView(scroll, scrollParams);

        sheet = new OrbitAssistantSheet.Builder(ui)
                .setTitle(localized(R.string.conversation_folder_2))
                .setView(root)
                .setPositiveButton(localized(R.string.close), null)
                .show();
        sheet.setOnDismissListener(dialog -> handler.removeCallbacksAndMessages(null));
        searchInput.setOnEditorActionListener((field, action, event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            if (pendingSearch != null) handler.removeCallbacks(pendingSearch);
            android.view.inputmethod.InputMethodManager keyboard = ui.activity.getSystemService(
                    android.view.inputmethod.InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
            load(currentPath, currentQuery);
            return true;
        });

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                String next = s == null ? "" : s.toString().trim();
                toggleClearButton(!next.isEmpty());
                if (next.equals(currentQuery)) return;
                currentQuery = next;
                requestSeq++;
                if (pendingSearch != null) handler.removeCallbacks(pendingSearch);
                pendingSearch = () -> {
                    renderHeader();
                    load(currentPath, currentQuery);
                };
                handler.postDelayed(pendingSearch, next.isEmpty() ? 0 : 200);
            }
        });

        renderHeader();
        load(currentPath, "");
    }

    private void toggleClearButton(boolean show) {
        if (show && clearSearch.getVisibility() != View.VISIBLE) {
            clearSearch.setVisibility(View.VISIBLE);
            ui.popIn(clearSearch, 0);
        } else if (!show && clearSearch.getVisibility() == View.VISIBLE) {
            clearSearch.setVisibility(View.GONE);
        }
    }

    private void renderHeader() {
        ui.expand(breadcrumbBar);
        breadcrumbBar.removeAllViews();
        addCrumb("~/", "", currentPath.isEmpty());
        if (!currentPath.isEmpty()) {
            String[] parts = currentPath.split("/");
            StringBuilder acc = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (parts[i].isEmpty()) continue;
                if (acc.length() > 0) acc.append('/');
                acc.append(parts[i]);
                String target = acc.toString();
                boolean last = i == parts.length - 1;
                TextView sep = ui.text("›", 13, FAINT);
                ui.padding(sep, 4, 0);
                ui.add(breadcrumbBar, sep, WRAP, WRAP);
                addCrumb(parts[i], target, last);
            }
        }
        breadcrumbScroll.post(() -> breadcrumbScroll.fullScroll(View.FOCUS_RIGHT));

        ui.expand(actionBar);
        actionBar.removeAllViews();
        if (!currentPath.isEmpty()) {
            int slash = currentPath.lastIndexOf('/');
            String parent = slash >= 0 ? currentPath.substring(0, slash) : "";
            ui.add(actionBar, ui.pill(localized(R.string.back), "back", false, () -> navigateTo(parent)), WRAP, 36);
            ui.gap(actionBar, 6);
            ui.add(actionBar, ui.pill(localized(R.string.use_this_folder), "check", true, () -> onSelect.accept(sheet, currentPath)), WRAP, 36);
            ui.gap(actionBar, 6);
        }
        ui.add(actionBar, ui.pill(localized(R.string.new_folder), "folder_add", false, this::promptCreateFolder), WRAP, 36);
    }

    private void addCrumb(String label, String targetPath, boolean active) {
        TextView chip = active ? ui.title(label, 12) : ui.text(label, 12, MUTED);
        chip.setSingleLine(true);
        ui.padding(chip, 9, 5);
        if (active) {
            chip.setBackground(ui.background(ITEM, 8, BORDER));
        } else {
            ui.clickable(chip, SURFACE, 8, 0, () -> navigateTo(targetPath));
            ui.tactile(chip);
        }
        ui.add(breadcrumbBar, chip, WRAP, WRAP);
    }

    private void navigateTo(String path) {
        currentPath = path == null ? "" : path;
        if (!currentQuery.isEmpty()) {
            currentQuery = "";
            if (pendingSearch != null) handler.removeCallbacks(pendingSearch);
            searchInput.setText("");
        }
        renderHeader();
        load(currentPath, "");
    }

    private void promptCreateFolder() {
        String location = currentPath.isEmpty() ? "~/" : "~/" + currentPath;
        ui.ask(localized(R.string.new_folder), localized(R.string.folder_name_in) + location, "", false, rawName -> {
            String name = rawName == null ? "" : rawName.trim();
            if (name.isEmpty()) {
                onToast.accept(localized(R.string.enter_a_name_for_the_folder));
                return;
            }
            JSONObject payload = new JSONObject();
            try {
                payload.put("path", currentPath);
                payload.put("name", name);
            } catch (JSONException ignored) { }
            requester.request("chat.folder.create", payload, result -> {
                if (sheet == null || !sheet.isShowing()) return;
                String createdPath = result.optString("path");
                onToast.accept(localized(R.string.folder_created) + createdPath);
                navigateTo(createdPath);
            }, onToast);
        });
    }

    private void showLoading(String message) {
        list.removeAllViews();
        LinearLayout box = ui.row();
        box.setGravity(Gravity.CENTER);
        ui.padding(box, 12, 24);
        OrbitDotsView dots = new OrbitDotsView(ui.activity);
        ui.add(box, dots, WRAP, WRAP);
        ui.gap(box, 10);
        ShimmerLabel label = new ShimmerLabel(ui.activity);
        label.setText(message);
        ui.add(box, label, WRAP, WRAP);
        ui.add(list, box, MATCH, WRAP);
        ui.reveal(box, 6, 0);
    }

    private View folderRow(String glyph, String title, String detail, Runnable onOpen, Runnable onPick, String pickDesc) {
        LinearLayout row = ui.row();
        ui.flex(row, ui.tile(glyph, title, detail, "", ACCENT, onOpen));
        ui.gap(row, 6);
        ImageView pick = ui.iconButton("check", pickDesc, 17, onPick);
        pick.setBackground(ui.ripple(ITEM, 10, BORDER));
        ui.add(row, pick, 44, 48);
        return row;
    }

    private void load(String path, String query) {
        load(path, query, "");
    }

    private void load(String path, String query, String cursor) {
        if (sheet == null || !sheet.isShowing()) return;
        final int seq = ++requestSeq;
        boolean append = !cursor.isEmpty();
        if (!append) {
            moreFolders = null;
            loadedFolders = 0;
            showLoading(query.isEmpty() ? localized(R.string.loading) : localized(R.string.searching_folders));
        } else if (moreFolders != null) {
            moreFolders.setEnabled(false);
            if (moreFolders instanceof TextView) ((TextView) moreFolders).setText(localized(R.string.searching_folders));
        }

        JSONObject payload = new JSONObject();
        try {
            payload.put("path", path);
            if (!query.isEmpty()) payload.put("query", query);
            if (append) payload.put("cursor", cursor);
        } catch (JSONException ignored) { }

        requester.request("chat.folders", payload, result -> {
            if (sheet == null || !sheet.isShowing() || seq != requestSeq) return;
            if (!append) list.removeAllViews();
            else if (moreFolders != null) list.removeView(moreFolders);
            moreFolders = null;
            int animIndex = 0;

            if (!append && path.isEmpty() && query.isEmpty() && !recentPaths.isEmpty()) {
                TextView recHeader = ui.text(localized(R.string.ui_recent), 11, MUTED);
                ui.padding(recHeader, 2, 4);
                ui.add(list, recHeader, MATCH, WRAP);
                for (String recent : recentPaths) {
                    if (recent == null || recent.isEmpty()) continue;
                    LinearLayout row = ui.row();
                    ui.flex(row, ui.tile("clock", "~/" + recent, localized(R.string.tap_to_use_now), "", ACCENT,
                            () -> onSelect.accept(sheet, recent)));
                    ui.gap(row, 6);
                    ImageView openBtn = ui.iconButton("folder", localized(R.string.open_2) + recent, 17, () -> navigateTo(recent));
                    openBtn.setBackground(ui.ripple(ITEM, 10, BORDER));
                    ui.add(row, openBtn, 44, 48);
                    ui.add(list, row, MATCH, WRAP);
                    ui.gap(list, 6);
                    ui.popIn(row, Math.min(animIndex++ * 24, 160));
                }
                TextView dirHeader = ui.text(localized(R.string.folders), 11, MUTED);
                ui.padding(dirHeader, 2, 6);
                ui.add(list, dirHeader, MATCH, WRAP);
            }

            JSONArray folders = result.optJSONArray("folders");
            int count = folders == null ? 0 : folders.length();
            loadedFolders += count;
            for (int i = 0; i < count; i++) {
                JSONObject child = folders.optJSONObject(i);
                if (child == null) continue;
                String childPath = child.optString("path");
                String name = child.optString("name");
                String detail = query.isEmpty() ? "" : "~/" + childPath;
                View row = folderRow("folder", name, detail,
                        () -> navigateTo(childPath),
                        () -> onSelect.accept(sheet, childPath),
                        localized(R.string.select) + name);
                ui.add(list, row, MATCH, WRAP);
                ui.gap(list, 6);
                ui.popIn(row, Math.min(animIndex++ * 22, 180));
            }

            String next = result.optString("next_cursor");
            if (!next.isEmpty()) {
                moreFolders = ui.button(localized(R.string.folder_search_more), () -> load(path, query, next));
                ui.add(list, moreFolders, MATCH, 41);
            } else if (loadedFolders == 0) {
                LinearLayout empty = ui.boxed(16);
                empty.setGravity(Gravity.CENTER_HORIZONTAL);
                ui.add(empty, ui.icon(query.isEmpty() ? "folder" : "search", 24, MUTED), 32, 32);
                ui.gap(empty, 8);
                TextView msg = ui.text(query.isEmpty()
                        ? localized(R.string.no_subfolders_here_yet)
                        : localized(R.string.no_folders_found_for) + query + "\".", 13, MUTED);
                msg.setGravity(Gravity.CENTER);
                ui.add(empty, msg, MATCH, WRAP);
                ui.gap(empty, 10);
                if (query.isEmpty()) {
                    ui.add(empty, ui.pill(localized(R.string.create_folder_here), "folder_add", true, this::promptCreateFolder), WRAP, 36);
                } else {
                    ui.add(empty, ui.pill(localized(R.string.clear_search_2), "close", false, () -> searchInput.setText("")), WRAP, 36);
                }
                ui.add(list, empty, MATCH, WRAP);
                ui.popIn(empty, 0);
            }
            if (!append) scroll.scrollTo(0, 0);
        }, error -> {
            if (sheet == null || !sheet.isShowing() || seq != requestSeq) return;
            if (!append) list.removeAllViews();
            else if (moreFolders != null) list.removeView(moreFolders);
            moreFolders = null;
            LinearLayout errBox = ui.boxed(14);
            ui.add(errBox, ui.text(error, 13, MUTED), MATCH, WRAP);
            ui.gap(errBox, 10);
            ui.add(errBox, ui.button(localized(R.string.try_again), () -> load(path, query)), MATCH, WRAP);
            if (!path.isEmpty()) {
                ui.gap(errBox, 10);
                ui.add(errBox, ui.button(localized(R.string.open_personal_folder), () -> navigateTo("")), MATCH, WRAP);
            }
            ui.add(list, errBox, MATCH, WRAP);
            ui.popIn(errBox, 0);
        });
    }
}
