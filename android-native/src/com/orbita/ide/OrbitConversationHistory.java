package com.orbita.ide;

import android.os.Handler;
import android.os.Looper;
import android.graphics.Color;
import android.text.Editable;
import android.text.InputFilter;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.orbita.ide.OrbitAssistantView.array;
import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantView.put;
import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

final class OrbitConversationHistory {
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final boolean development;
    private final String active;
    private final String project;
    private final Consumer<JSONObject> open;
    private final Runnable archiveActive;
    private final EditText search;
    private final ListView list;
    private final TextView status;
    private final HistoryAdapter adapter;
    private final TextView folderFilter;
    private final TextView historyFilter;
    private final TextView archiveFilter;
    private final OrbitAssistantSheet sheet;
    private final Runnable searchLater = this::load;
    private boolean folderOnly;
    private boolean archived;
    private boolean oldestFirst;
    private long revision;

    OrbitConversationHistory(OrbitAssistantView owner, boolean development, String active, String project,
                             Consumer<JSONObject> open, Runnable archiveActive) {
        this.owner = owner;
        ui = owner.ui;
        this.development = development;
        this.active = active;
        this.project = project;
        this.open = open;
        this.archiveActive = archiveActive;

        LinearLayout body = ui.column();
        LinearLayout searchBox = ui.row();
        ui.padding(searchBox, 11, 0);
        searchBox.setBackground(ui.background(BG, 13, BORDER));
        ui.add(searchBox, ui.icon("search", 17, MUTED), 22, 22);
        ui.gap(searchBox, 8);
        search = ui.field(localized(R.string.search_conversations), "", false);
        search.setFilters(new InputFilter[]{new InputFilter.LengthFilter(200)});
        search.setTextSize(15);
        search.setBackgroundColor(Color.TRANSPARENT);
        search.setMinHeight(0);
        search.setPadding(0, 0, 0, 0);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnFocusChangeListener((view, focused) -> searchBox.setBackground(
                ui.background(BG, 13, focused ? 0xff606060 : BORDER)));
        ui.flex(searchBox, search);
        View clear = ui.iconButton("close", localized(R.string.clear_search), 15, () -> search.setText(""));
        clear.setVisibility(View.GONE);
        ui.add(searchBox, clear, 36, 40);
        TextView shortcut = ui.text("Ctrl  F", 10, MUTED);
        ui.padding(shortcut, 6, 2);
        shortcut.setBackground(ui.background(ITEM, 6, 0));
        ui.add(searchBox, shortcut, WRAP, WRAP);
        ui.add(body, searchBox, MATCH, 40);
        ui.gap(body, 10);

        LinearLayout filters = ui.row();
        LinearLayout segments = ui.row();

        historyFilter = filter("clock", localized(R.string.history_active), () -> setArchived(false));
        archiveFilter = filter("folder", localized(R.string.history_archived), () -> setArchived(true));
        ui.add(segments, historyFilter, WRAP, 33);
        ui.gap(segments, 6);
        ui.add(segments, archiveFilter, WRAP, 33);
        ui.add(filters, segments, WRAP, WRAP);
        folderFilter = ui.pill(localized(R.string.history_all_folders), "folder", false, this::toggleFolder);
        filters.addView(new View(ui.activity), new LinearLayout.LayoutParams(0, 0, 1));
        if (development && (!active.isEmpty() || !project.isEmpty())) {
            folderFilter.setTextSize(11);
            ui.add(filters, folderFilter, WRAP, 39);
        }
        View sort = ui.iconButton("sliders", localized(R.string.history_sort), 16, this::chooseOrder);
        sort.setBackground(ui.ripple(BG, 11, BORDER));
        ui.gap(filters, 5);
        ui.add(filters, sort, 34, 34);
        ui.add(body, filters, MATCH, WRAP);
        updateFilters();
        ui.gap(body, 10);


        FrameLayout results = new FrameLayout(ui.activity);
        list = new ListView(ui.activity);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setVerticalScrollBarEnabled(false);
        list.setPadding(0, ui.dp(4), 0, ui.dp(10));
        list.setClipToPadding(false);
        adapter = new HistoryAdapter();
        list.setAdapter(adapter);
        results.addView(list, new FrameLayout.LayoutParams(MATCH, MATCH));
        status = ui.text("", 14, MUTED);
        status.setGravity(Gravity.CENTER);
        ui.padding(status, 16, 0);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        results.addView(status, new FrameLayout.LayoutParams(MATCH, MATCH));
        list.setEmptyView(status);
        ui.flex(body, results);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                clear.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
                shortcut.setVisibility(text.length() == 0 ? View.VISIBLE : View.GONE);
                if (text.length() > 0) searchBox.setPadding(ui.dp(11), 0, ui.dp(4), 0);
                else ui.padding(searchBox, 11, 0);
                revision++;
                handler.removeCallbacks(searchLater);
                handler.postDelayed(searchLater, 260);
            }
            @Override public void afterTextChanged(Editable text) { }
        });
        search.setOnEditorActionListener((field, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            InputMethodManager keyboard = ui.activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
            load();
            return true;
        });
        sheet = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.conversations))
                .setHistoryHeader(localized(R.string.manage_conversation_history)).setFixedView(body).create();
        sheet.setOnKeyListener((dialog, key, event) -> {
            if (key != android.view.KeyEvent.KEYCODE_F || !event.isCtrlPressed()) return false;
            if (event.getAction() == android.view.KeyEvent.ACTION_UP) {
                search.requestFocus();
                InputMethodManager keyboard = ui.activity.getSystemService(InputMethodManager.class);
                if (keyboard != null) keyboard.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
            }
            return true;
        });
        sheet.setOnDismissListener(dialog -> handler.removeCallbacksAndMessages(null));
        sheet.show();
        showStatus(localized(R.string.loading));
        load();
    }

    private void toggleFolder() {
        folderOnly = !folderOnly;
        updateFilters();
        showStatus(localized(R.string.loading));
        load();
    }

    private void setArchived(boolean next) {
        if (archived == next) return;
        archived = next;
        updateFilters();
        showStatus(localized(R.string.loading));
        load();
    }

    private void chooseOrder() {
        ui.choose(localized(R.string.history_sort),
                new String[]{localized(R.string.history_newest), localized(R.string.history_oldest)}, selected -> {
                    oldestFirst = selected == 1;
                    load();
                });
    }

    private TextView filter(String glyph, String caption, Runnable action) {
        return ui.pill(caption, glyph, false, action);
    }

    private void updateFilters() {
        filterState(historyFilter, !archived);
        filterState(archiveFilter, archived);
        folderFilter.setText(localized(folderOnly ? R.string.history_this_folder : R.string.history_all_folders));
        folderFilter.setSelected(folderOnly);
    }

    private void filterState(TextView button, boolean selected) {
        button.setSelected(selected);
        button.setTextColor(selected ? TEXT : MUTED);
        button.setBackground(ui.ripple(selected ? 0xff29292c : 0xff19191b, 13, BORDER));
    }

    private void load() {
        if (!sheet.isShowing()) return;
        handler.removeCallbacks(searchLater);
        long request = ++revision;
        String query = search.getText().toString().trim();
        JSONObject input = json("type", development ? "dev" : "chat", "query", query, "archived", archived, "oldest_first", oldestFirst);
        if (folderOnly) {
            if (!active.isEmpty()) put(input, "folder_session_id", active);
            else put(input, "project_id", project);
        }
        owner.request("chat.sessions", input, response -> {
            if (!sheet.isShowing() || request != revision) return;
            JSONArray sessions = array(response, "items");
            if (sessions.length() == 0) {
                int message = R.string.no_previous_conversations;
                if (!query.isEmpty()) message = R.string.history_no_matches;
                else if (archived) message = R.string.history_no_archived;
                else if (folderOnly) message = R.string.no_conversations_in_this_folder;
                showStatus(localized(message));
            } else draw(sessions, query);
        }, error -> {
            if (sheet.isShowing() && request == revision) showStatus(error);
        });
    }

    private void showStatus(String message) {
        status.setText(message);
        adapter.entries.clear();
        adapter.notifyDataSetChanged();
    }

    private void draw(JSONArray sessions, String query) {
        adapter.entries.clear();
        adapter.query = normalized(SPACES.matcher(query).replaceAll(" "));
        LocalDate today = LocalDate.now();
        int previous = 0;
        for (int i = 0; i < sessions.length(); i++) {
            JSONObject session = sessions.optJSONObject(i);
            if (session == null) continue;
            LocalDate updated = Instant.ofEpochSecond(session.optLong("updated_at")).atZone(ZoneId.systemDefault()).toLocalDate();
            int section = section(updated, today);
            if (section != previous) {
                adapter.entries.add(new Entry(section, null));
                previous = section;
            }
            adapter.entries.add(new Entry(0, session));
        }
        adapter.notifyDataSetChanged();
        list.setSelection(0);
    }

    private static int section(LocalDate updated, LocalDate today) {
        if (!updated.isBefore(today)) return R.string.today;
        if (updated.equals(today.minusDays(1))) return R.string.history_yesterday;
        if (!updated.isBefore(today.minusDays(6))) return R.string.history_recent;
        return R.string.history_older;
    }

    private static final class Entry {
        final int section;
        final JSONObject session;
        Entry(int section, JSONObject session) {
            this.section = section;
            this.session = session;
        }
    }

    private final class HistoryAdapter extends BaseAdapter {
        final ArrayList<Entry> entries = new ArrayList<>();
        String query = "";

        @Override public int getCount() { return entries.size(); }
        @Override public Entry getItem(int index) { return entries.get(index); }
        @Override public long getItemId(int index) { return index; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int index) { return getItem(index).section == 0 ? 0 : 1; }
        @Override public View getView(int index, View recycled, ViewGroup parent) {
            Entry entry = getItem(index);
            if (entry.section != 0) {
                TextView heading = recycled == null ? ui.title("", 11) : (TextView) recycled;
                heading.setText(localized(entry.section));
                heading.setTextColor(MUTED);
                if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
                heading.setPadding(ui.dp(9), ui.dp(index == 0 ? 9 : 18), ui.dp(9), ui.dp(6));
                return heading;
            }
            HistoryRow row = recycled == null ? new HistoryRow() : (HistoryRow) recycled;
            boolean first = index == 0 || getItem(index - 1).section != 0;
            boolean last = index + 1 == getCount() || getItem(index + 1).section != 0;
            row.bind(entry.session, query, first, last);
            return row;
        }
    }

    private final class HistoryRow extends LinearLayout {
        private final LinearLayout target;
        private final TextView name;
        private final TextView folder;
        private final TextView match;
        private final View actions;
        private final TextView timestamp;
        private final View tile;
        private JSONObject session;

        HistoryRow() {
            super(OrbitConversationHistory.this.ui.activity);
            setGravity(Gravity.CENTER_VERTICAL);
            ui.padding(this, 9, 0);
            tile = ui.icon(development ? "terminal" : "message", 17, TEXT);
            tile.setBackground(ui.background(0xff232326, 9, 0));
            ui.add(this, tile, 32, 32);
            target = ui.column();
            target.setGravity(Gravity.CENTER_VERTICAL);
            target.setMinimumHeight(ui.dp(49));
            ui.padding(target, 9, 7);
            name = ui.title("", 14);
            ui.single(name);
            ui.add(target, name, MATCH, WRAP);
            folder = ui.text("", 11, MUTED);
            ui.single(folder);
            folder.setPadding(0, ui.dp(2), 0, 0);
            ui.add(target, folder, MATCH, WRAP);
            match = ui.text("", 12, MUTED);
            ui.single(match);
            match.setEllipsize(android.text.TextUtils.TruncateAt.END);
            match.setLineSpacing(ui.dp(2), 1);
            match.setPadding(0, ui.dp(4), 0, 0);
            ui.add(target, match, MATCH, WRAP);
            ui.clickable(target, Color.TRANSPARENT, 8, 0, this::openRow);
            ui.tactile(target);
            ui.flex(this, target);
            timestamp = ui.text("", 10, MUTED);
            ui.single(timestamp);
            timestamp.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            ui.add(this, timestamp, WRAP, 44);
            actions = ui.iconButton("dots_h", localized(R.string.conversation_options), 16,
                    () -> actions(session.optString("id"), session.optString("title")));
            ui.add(this, actions, 36, 48);
        }

        void bind(JSONObject item, String query, boolean first, boolean last) {
            session = item;
            boolean selected = !archived && item.optString("id").equals(active);
            float top = first ? ui.dp(13) : 0;
            float bottom = last ? ui.dp(13) : 0;
            android.graphics.drawable.GradientDrawable background = ui.background(selected ? 0xff1c1c1f : 0xff141416, 0, 0xff242427);
            background.setCornerRadii(new float[]{top, top, top, top, bottom, bottom, bottom, bottom});
            setBackground(background);
            target.setSelected(selected);
            name.setText(highlight(item.optString("title", localized(R.string.conversation)), query));
            String path = development && !folderOnly ? item.optString("folderPath") : "";
            if (development && !folderOnly && path.isEmpty() && !item.isNull("project_title")) {
                path = item.optString("project_title");
            }
            folder.setVisibility(path.isEmpty() ? GONE : VISIBLE);
            folder.setText(highlight(path, query));
            long updated = item.optLong("updated_at");
            java.time.ZonedDateTime date = Instant.ofEpochSecond(updated).atZone(ZoneId.systemDefault());
            timestamp.setText(date.format(java.time.format.DateTimeFormatter.ofPattern(
                    date.toLocalDate().equals(LocalDate.now()) ? "HH:mm" : "d MMM", Locale.getDefault())));
            String excerpt = item.optString("match_excerpt");
            if (excerpt.isEmpty()) excerpt = item.optString("preview");
            if (excerpt.isEmpty() && !path.isEmpty()) excerpt = path;
            folder.setVisibility(GONE);
            match.setVisibility(excerpt.isEmpty() ? GONE : VISIBLE);
            match.setText(highlight(excerpt, query));
        }

        private void openRow() {
            if (archived) restore(session.optString("id"));
            else {
                sheet.dismiss();
                open.accept(session);
            }
        }
    }

    private static String normalized(String value) {
        return MARKS.matcher(Normalizer.normalize(value.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD)).replaceAll("");
    }

    private CharSequence highlight(String text, String query) {
        if (query.isEmpty() || text.isEmpty()) return text;
        int match = normalized(text).indexOf(query);
        if (match < 0) return text;
        int first = -1;
        int written = 0;
        for (int i = 0; i < text.length();) {
            int end = i + Character.charCount(text.codePointAt(i));
            written += normalized(text.substring(i, end)).length();
            if (written > match && first < 0) first = i;
            if (written >= match + query.length() && first >= 0) {
                SpannableString styled = new SpannableString(text);
                styled.setSpan(new ForegroundColorSpan(TEXT), first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                return styled;
            }
            i = end;
        }
        return text;
    }

    private void actions(String id, String title) {
        if (archived) {
            ui.choose(title, new String[]{localized(R.string.ui_restore)}, index -> restore(id));
            return;
        }
        String[] labels = {localized(R.string.rename), localized(R.string.ui_archive)};
        ui.choose(title, labels, index -> {
            if (index == 0) {
                ui.ask(localized(R.string.history_rename_conversation), localized(R.string.history_title), title,
                        false, name -> change("chat.rename", json("session_id", id, "title", name), this::load));
            } else {
                ui.confirm(localized(R.string.history_archive_conversation),
                        localized(R.string.history_archive_description), localized(R.string.ui_archive),
                        () -> change("chat.archive", json("session_id", id), () -> {
                            if (id.equals(active)) {
                                if (sheet.isShowing()) sheet.dismiss();
                                archiveActive.run();
                            } else load();
                        }));
            }
        });
    }

    private void restore(String id) {
        ui.confirm(localized(R.string.history_restore_conversation), localized(R.string.history_restore_description),
                localized(R.string.ui_restore), () -> change("chat.unarchive", json("session_id", id), this::load));
    }

    private void change(String action, JSONObject data, Runnable success) {
        owner.request(action, data, result -> success.run(), owner::toast);
    }
}
