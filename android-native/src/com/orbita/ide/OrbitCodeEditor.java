package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class OrbitCodeEditor {
    interface Save {
        void write(String value, Runnable success, java.util.function.Consumer<String> failure);
    }

    interface Ask {
        void send(String question, String text, int bytes);
    }

    private static final int UNDO_LIMIT = 180;
    private static final int SYNTAX_LIMIT = 90_000;
    private static final Pattern TOKENS = Pattern.compile(
            "/\\*[\\s\\S]*?\\*/|//[^\\n]*|<!--[^>]*-->|#[ \\t][^\\n]*|"
            + "\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|"
            + "\\b(?:if|else|for|while|class|interface|def|function|return|import|from|const|let|var|"
            + "public|private|final|static|new|try|catch|throw|async|await|true|false|null|None)\\b|\\b\\d+(?:\\.\\d+)?\\b");
    private final OrbitAssistantViewVisual ui;
    private final String original;
    private final String filename;
    private final Save save;
    private final Ask ask;
    private final java.util.function.Consumer<String> draft;
    private final ArrayDeque<Change> undo = new ArrayDeque<>();
    private final ArrayDeque<Change> redo = new ArrayDeque<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable renderSyntax = this::highlight;
    private CodeField editor;
    private TextView status;
    private TextView undoButton;
    private TextView redoButton;
    private OrbitAssistantSheet dialog;
    private String initialText;
    private String removed = "";
    private String lastSearch = "";
    private boolean replay;
    private boolean wrap;
    private boolean saved;

    OrbitCodeEditor(OrbitAssistantViewVisual ui, String filename, String original, String initialText,
                    Save save, Ask ask, java.util.function.Consumer<String> draft) {
        this.ui = ui;
        this.filename = filename;
        this.original = original;
        this.initialText = initialText;
        this.save = save;
        this.ask = ask;
        this.draft = draft;
    }

    void show() {
        LinearLayout panel = ui.column();
        HorizontalScrollView tools = new HorizontalScrollView(ui.activity);
        tools.setHorizontalScrollBarEnabled(false);
        LinearLayout toolbar = ui.row();
        tools.addView(toolbar);
        undoButton = tool(toolbar, localized(R.string.undo), () -> replay(false));
        redoButton = tool(toolbar, localized(R.string.editor_redo), () -> replay(true));
        tool(toolbar, localized(R.string.editor_find_replace), this::search);
        tool(toolbar, localized(R.string.editor_go_line), this::goTo);
        tool(toolbar, localized(R.string.editor_indent), () -> indent(false));
        tool(toolbar, localized(R.string.editor_outdent), () -> indent(true));
        tool(toolbar, localized(R.string.editor_wrap), this::toggleWrap);
        tool(toolbar, localized(R.string.editor_ask_ai), this::ask);
        ui.add(panel, tools, MATCH, 40);
        ui.gap(panel, 6);
        editor = new CodeField();
        editor.setText(initialText);
        initialText = null;
        editor.setSelection(0);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextSize(13);
        editor.setTextColor(BODY);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setHorizontallyScrolling(true);
        editor.setPadding(ui.dp(50), ui.dp(10), ui.dp(12), ui.dp(10));
        editor.setBackground(ui.background(TERMINAL, 12, BORDER));
        editor.setVerticalScrollBarEnabled(true);
        editor.setHorizontalScrollBarEnabled(true);
        editor.setSelectAllOnFocus(false);
        editor.setShowSoftInputOnFocus(true);
        editor.setFilters(new InputFilter[] {this::carryIndent});
        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {
                if (!replay) removed = text.subSequence(start, start + count).toString();
            }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                if (!replay && (before > 0 || count > 0)) {
                    if (undo.size() == UNDO_LIMIT) undo.removeFirst();
                    if (before + count > 512_000) undo.clear();
                    undo.addLast(new Change(start, removed, text.subSequence(start, start + count).toString()));
                    redo.clear();
                }
            }
            @Override public void afterTextChanged(Editable text) {
                scheduleSyntax();
                updateStatus();
            }
        });
        int screen = ui.activity.getResources().getConfiguration().screenHeightDp;
        ui.add(panel, editor, MATCH, Math.max(245, (int) (screen * .57)));
        status = ui.text("", 11, MUTED);
        ui.padding(status, 4, 6);
        ui.add(panel, status, MATCH, WRAP);
        dialog = new OrbitAssistantSheet.Builder(ui).setTitle(filename).setView(panel)
                .setNegativeButton(localized(R.string.close), null)
                .setPositiveButton(localized(R.string.save), null).create();
        dialog.setOnShowListener(open -> {
            dialog.getButton(-1).setOnClickListener(view -> save());
            dialog.getButton(-2).setOnClickListener(view -> close());
        });
        dialog.setOnDismissListener(closed -> {
            handler.removeCallbacksAndMessages(null);
            draft.accept(saved ? original : content());
        });
        // The native sheet can also be dismissed by the drag handle. Drafts survive either exit.
        dialog.show();
        scheduleSyntax();
        updateStatus();
    }

    private TextView tool(LinearLayout toolbar, String label, Runnable action) {
        TextView button = ui.pill(label, null, false, action);
        ui.add(toolbar, button, WRAP, 35);
        ui.gap(toolbar, 5);
        return button;
    }

    private CharSequence carryIndent(CharSequence source, int start, int end, Spanned dest, int from, int to) {
        if (replay || end - start != 1 || source.charAt(start) != '\n') return null;
        int line = from;
        while (line > 0 && dest.charAt(line - 1) != '\n') line--;
        int position = line;
        while (position < from && (dest.charAt(position) == ' ' || dest.charAt(position) == '\t')) position++;
        String prefix = dest.subSequence(line, position).toString();
        if (from > line && "{[:(".indexOf(dest.charAt(from - 1)) >= 0) prefix += "    ";
        return prefix.isEmpty() ? null : "\n" + prefix;
    }

    private String content() { return editor.getText().toString(); }

    private void save() {
        String value = content();
        dialog.getButton(-1).setEnabled(false);
        editor.setEnabled(false);
        save.write(value, () -> {
            saved = true;
            dialog.dismiss();
        }, error -> {
            dialog.getButton(-1).setEnabled(true);
            editor.setEnabled(true);
            status.setText(error);
        });
    }

    private void close() {
        dialog.dismiss();
    }

    private void replay(boolean forward) {
        ArrayDeque<Change> source = forward ? redo : undo;
        ArrayDeque<Change> target = forward ? undo : redo;
        if (source.isEmpty()) return;
        Change change = source.removeLast();
        String before = forward ? change.before : change.after;
        String after = forward ? change.after : change.before;
        replay = true;
        try {
            editor.getText().replace(change.start, change.start + before.length(), after);
            editor.setSelection(change.start + after.length());
        } finally {
            replay = false;
        }
        target.addLast(change);
        updateStatus();
    }

    private void search() {
        LinearLayout fields = ui.column();
        EditText find = ui.field(localized(R.string.editor_find), lastSearch, false);
        EditText replace = ui.field(localized(R.string.editor_replacement), "", false);
        ui.add(fields, find, MATCH, WRAP);
        ui.gap(fields, 8);
        ui.add(fields, replace, MATCH, WRAP);
        OrbitAssistantSheet sheet = new OrbitAssistantSheet.Builder(ui)
                .setTitle(localized(R.string.editor_find_replace)).setView(fields)
                .setPositiveButton(localized(R.string.editor_find_next), null)
                .setNeutralButton(localized(R.string.editor_replace_all), null)
                .setNegativeButton(localized(R.string.close), null).create();
        sheet.setOnShowListener(open -> {
            sheet.getButton(-1).setOnClickListener(view -> {
                lastSearch = find.getText().toString();
                if (lastSearch.isEmpty()) return;
                if (findNext()) sheet.dismiss();
                else find.setError(localized(R.string.editor_no_match));
            });
            sheet.getButton(-3).setOnClickListener(view -> {
                lastSearch = find.getText().toString();
                if (lastSearch.isEmpty()) return;
                String previous = content();
                if (!previous.contains(lastSearch)) {
                    find.setError(localized(R.string.editor_no_match));
                    return;
                }
                editor.getText().replace(0, editor.length(), previous.replace(lastSearch, replace.getText()));
                sheet.dismiss();
            });
        });
        sheet.show();
    }

    private boolean findNext() {
        if (lastSearch.isEmpty()) return false;
        String text = content();
        int next = text.indexOf(lastSearch, Math.max(0, editor.getSelectionEnd()));
        if (next < 0) next = text.indexOf(lastSearch);
        if (next < 0) return false;
        editor.requestFocus();
        editor.setSelection(next, next + lastSearch.length());
        return true;
    }

    private void goTo() {
        ui.ask(localized(R.string.editor_go_line), localized(R.string.editor_line_number), "", false, value -> {
            try {
                int line = Integer.parseInt(value.trim());
                if (line < 1) return;
                String text = content();
                int offset = 0;
                for (int count = 1; count < line; count++) {
                    offset = text.indexOf('\n', offset) + 1;
                    if (offset == 0) { offset = text.length(); break; }
                }
                editor.requestFocus();
                editor.setSelection(offset);
            } catch (NumberFormatException ignored) { }
        });
    }

    private void indent(boolean remove) {
        int from = Math.max(0, editor.getSelectionStart()), to = Math.max(from, editor.getSelectionEnd());
        String text = content();
        if (!remove && from == to) {
            editor.getText().insert(from, "    ");
            return;
        }
        int first = from == 0 ? 0 : text.lastIndexOf('\n', from - 1) + 1;
        int position = to > from && text.charAt(to - 1) == '\n' ? to - 1 : to;
        int end = text.indexOf('\n', position);
        if (end < 0) end = text.length();
        String[] lines = text.substring(first, end).split("\\n", -1);
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            int spaces = 0;
            while (spaces < 4 && spaces < line.length() && line.charAt(spaces) == ' ') spaces++;
            if (line.startsWith("\t")) spaces = 1;
            lines[index] = remove ? line.substring(spaces) : "    " + line;
        }
        String indented = String.join("\n", lines);
        editor.getText().replace(first, end, indented);
        editor.setSelection(first, first + indented.length());
    }

    private void toggleWrap() {
        wrap = !wrap;
        editor.setHorizontallyScrolling(!wrap);
        if (wrap) editor.scrollTo(0, editor.getScrollY());
        updateStatus();
    }

    private void ask() {
        int start = Math.max(0, editor.getSelectionStart());
        int end = Math.max(0, editor.getSelectionEnd());
        String selected = start == end ? content() : content().substring(Math.min(start, end), Math.max(start, end));
        int bytes = selected.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > 262_144) {
            status.setText(localized(R.string.attach_a_text_file_of_up_to));
            return;
        }
        ui.ask(localized(R.string.editor_ask_ai), localized(R.string.editor_ai_question), "", true, question -> {
            if (question.trim().isEmpty()) return;
            dialog.dismiss();
            ask.send(question.trim(), selected, bytes);
        });
    }

    private void updateStatus() {
        if (status == null) return;
        Editable text = editor.getText();
        int offset = Math.max(0, Math.min(text.length(), editor.getSelectionEnd()));
        int line = 1, col = 1;
        for (int index = 0; index < offset; index++) {
            if (text.charAt(index) == '\n') { line++; col = 1; }
            else col++;
        }
        boolean dirty = !original.contentEquals(text);
        status.setText(ui.activity.getString(R.string.editor_status, line, col, text.length())
                + (dirty ? "  ·  " + localized(R.string.editor_unsaved) : "")
                + (wrap ? "  ·  " + localized(R.string.editor_wrap) : ""));
        undoButton.setEnabled(!undo.isEmpty());
        redoButton.setEnabled(!redo.isEmpty());
        undoButton.setAlpha(undo.isEmpty() ? .45f : 1f);
        redoButton.setAlpha(redo.isEmpty() ? .45f : 1f);
    }

    private void scheduleSyntax() {
        handler.removeCallbacks(renderSyntax);
        handler.postDelayed(renderSyntax, 160);
    }

    private void highlight() {
        Editable text = editor.getText();
        for (Syntax color : text.getSpans(0, text.length(), Syntax.class)) text.removeSpan(color);
        if (text.length() > SYNTAX_LIMIT) return;
        Matcher matches = TOKENS.matcher(text.toString());
        while (matches.find()) {
            char first = text.charAt(matches.start());
            int color = first == '/' || first == '#' || first == '<' ? 0xff7eaa93
                    : first == '"' || first == '\'' ? 0xffe4bd89
                    : Character.isDigit(first) ? 0xffe3a780 : 0xffc5b5f5;
            text.setSpan(new Syntax(color), matches.start(), matches.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private static final class Syntax extends ForegroundColorSpan {
        Syntax(int color) { super(color); }
    }

    private static final class Change {
        final int start;
        final String before;
        final String after;
        Change(int start, String before, String after) {
            this.start = start;
            this.before = before;
            this.after = after;
        }
    }

    private final class CodeField extends EditText {
        private final Paint gutter = new Paint(Paint.ANTI_ALIAS_FLAG);

        CodeField() { super(ui.activity); }

        @Override protected void onSelectionChanged(int start, int end) {
            super.onSelectionChanged(start, end);
            updateStatus();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Layout layout = getLayout();
            if (layout == null) return;
            float left = getScrollX();
            int top = getTotalPaddingTop();
            gutter.setColor(SURFACE);
            canvas.drawRect(left + 1, getScrollY() + 1, left + ui.dp(41), getScrollY() + getHeight() - 1, gutter);
            gutter.setColor(FAINT);
            gutter.setTextSize(getTextSize() * .82f);
            gutter.setTypeface(Typeface.MONOSPACE);
            gutter.setTextAlign(Paint.Align.RIGHT);
            Editable text = getText();
            int first = layout.getLineForVertical(Math.max(0, getScrollY() - top));
            int last = layout.getLineForVertical(getScrollY() + getHeight() - top);
            int number = 1;
            for (int index = 0; index < layout.getLineStart(first); index++) if (text.charAt(index) == '\n') number++;
            for (int row = first; row <= last; row++) {
                int index = layout.getLineStart(row);
                if (row != first && index > 0 && text.charAt(index - 1) == '\n') number++;
                if (index == 0 || text.charAt(index - 1) == '\n') {
                    canvas.drawText(String.valueOf(number), left + ui.dp(34), top + layout.getLineBaseline(row), gutter);
                }
            }
        }

        @Override public boolean onKeyShortcut(int keyCode, KeyEvent event) {
            if (event.isCtrlPressed()) {
                switch (keyCode) {
                    case KeyEvent.KEYCODE_Z: replay(event.isShiftPressed()); return true;
                    case KeyEvent.KEYCODE_Y: replay(true); return true;
                    case KeyEvent.KEYCODE_F: search(); return true;
                    case KeyEvent.KEYCODE_G: goTo(); return true;
                    case KeyEvent.KEYCODE_S: save(); return true;
                }
            }
            return super.onKeyShortcut(keyCode, event);
        }

        @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_TAB) { indent(event.isShiftPressed()); return true; }
            if (keyCode == KeyEvent.KEYCODE_F3 && findNext()) return true;
            return super.onKeyDown(keyCode, event);
        }
    }
}
