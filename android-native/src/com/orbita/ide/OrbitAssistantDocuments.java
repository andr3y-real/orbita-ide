package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

final class OrbitAssistantDocuments {
    private static final int MAX_BYTES = 256 * 1024;
    private final OrbitAssistantView owner;
    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Consumer<List<Uri>> pending;
    private int capacity;

    OrbitAssistantDocuments(OrbitAssistantView owner) {
        this.owner = owner;
        activity = owner.activity;
    }

    void close() {
        pending = null;
        worker.shutdownNow();
    }

    void pick(int remaining, Consumer<JSONObject> callback) {
        if (remaining <= 0) {
            owner.toast(localized(R.string.attach_up_to_four_files));
            return;
        }
        launch(remaining, selected -> worker.execute(() -> readAttachments(selected, callback)));
    }

    void pickForProject(Consumer<List<Uri>> callback) {
        launch(Integer.MAX_VALUE, callback);
    }

    private void launch(int remaining, Consumer<List<Uri>> callback) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, remaining > 1);
        capacity = remaining;
        pending = callback;
        try {
            activity.startActivityForResult(intent, OrbitActivityRequests.CHAT_DOCUMENTS);
        } catch (RuntimeException error) {
            pending = null;
            owner.toast(localized(R.string.android_has_not_found_an_application_for));
        }
    }

    boolean handleResult(int request, int result, Intent data) {
        if (request != OrbitActivityRequests.CHAT_DOCUMENTS) return false;
        Consumer<List<Uri>> callback = pending;
        pending = null;
        if (result != Activity.RESULT_OK || callback == null || data == null) return true;
        LinkedHashSet<Uri> selected = new LinkedHashSet<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) selected.add(uri);
            }
        }
        if (data.getData() != null) selected.add(data.getData());
        if (selected.isEmpty()) {
            owner.toast(localized(R.string.chat_attachment_unreadable));
            return true;
        }
        if (selected.size() > capacity) {
            owner.toast(localized(R.string.attach_up_to_four_files));
            return true;
        }
        callback.accept(new ArrayList<>(selected));
        return true;
    }

    private void readAttachments(List<Uri> selected, Consumer<JSONObject> callback) {
        for (Uri uri : selected) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                JSONObject attachment = read(uri);
                onScreen(() -> callback.accept(attachment));
            } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException error) {
                onScreen(() -> owner.toast(localized(R.string.chat_attachment_text_limit)));
            } catch (IOException | SecurityException error) {
                onScreen(() -> owner.toast(localized(R.string.chat_attachment_unreadable)));
            }
        }
    }

    private JSONObject read(Uri uri) throws IOException {
        if (!"content".equals(uri.getScheme())) throw new FileNotFoundException();
        try (InputStream stream = activity.getContentResolver().openInputStream(uri)) {
            if (stream == null) throw new FileNotFoundException();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int count; (count = stream.read(buffer)) != -1;) {
                if (output.size() + count > MAX_BYTES) throw new IllegalArgumentException();
                output.write(buffer, 0, count);
            }
            byte[] bytes = output.toByteArray();
            for (byte item : bytes) {
                if (item == 0) throw new IllegalArgumentException();
            }
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            return OrbitAssistantView.json("name", displayName(activity.getContentResolver(), uri), "size", bytes.length, "content", text);
        }
    }

    static String displayName(ContentResolver resolver, Uri uri) {
        String name = null;
        try (Cursor row = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (row != null && row.moveToFirst()) name = row.getString(0);
        } catch (RuntimeException ignored) {
            // Some document providers support opening a URI without exposing metadata.
        }
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) name = "attachment.txt";
        int count = name.codePointCount(0, name.length());
        return count <= 255 ? name : name.substring(0, name.offsetByCodePoints(0, 255));
    }

    private void onScreen(Runnable action) {
        activity.runOnUiThread(() -> {
            if (!activity.isDestroyed()) action.run();
        });
    }
}
