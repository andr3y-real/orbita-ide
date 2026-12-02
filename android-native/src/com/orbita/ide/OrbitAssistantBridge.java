package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Client for the authenticated Termux service. The Android activity never holds the agent's keys. */
final class OrbitAssistantBridge {
    interface Reply {
        void success(JSONObject value);
        void failure(String message);
    }

    interface ChatReply extends Reply {
        void started(JSONObject value);
        default void progress(JSONObject value) { }
        void delta(String text);
    }

    interface AudioReply {
        void success(File audio);
        void failure(String message);
    }

    enum Availability { ONLINE, OFFLINE, INVALID }

    static final int DEFAULT_PORT = 8766;
    private static final String KEY_ALIAS = "orbita-ide-bridge-token";
    private static final int MAX_JSON = 24 * 1024 * 1024;
    private static final int MAX_AUDIO = 32 * 1024 * 1024;
    private static OrbitAssistantBridge instance;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(3);
    private final SharedPreferences preferences;
    private final Context app;
    private String credential;
    private int pairingRevision;

    static synchronized OrbitAssistantBridge get(Context context) {
        if (instance == null) instance = new OrbitAssistantBridge(context.getApplicationContext());
        return instance;
    }

    private OrbitAssistantBridge(Context app) {
        this.app = app;
        preferences = app.getSharedPreferences("orbita-ide-assistant", Context.MODE_PRIVATE);
    }

    SharedPreferences preferences() { return preferences; }
    int port() { return preferences.getInt("port", DEFAULT_PORT); }
    boolean configured() { return preferences.contains("bridge_token"); }

    static boolean validToken(String token) {
        return token != null && token.length() >= 32 && token.length() <= 1024
                && token.chars().allMatch(character -> character > 32 && character < 127);
    }

    synchronized void pair(int port, String token, Reply reply) {
        if (port < 1 || port > 65535 || !validToken(token)) {
            ui.post(() -> reply.failure(localized(R.string.enter_the_local_port_and_bridge_token)));
            return;
        }
        int revision = ++pairingRevision;
        workers.execute(() -> {
            try {
                JSONObject status = handshake(port, token);
                savePairing(revision, port, token);
                ui.post(() -> reply.success(status));
            } catch (GeneralSecurityException error) {
                ui.post(() -> reply.failure(localized(R.string.android_was_unable_to_encrypt_the_bridge)));
            } catch (IOException error) {
                ui.post(() -> reply.failure(message(error)));
            }
        });
    }

    void checkPairing(Reply reply) {
        workers.execute(() -> {
            try {
                ConnectionCredentials saved = credentials();
                JSONObject status = handshake(saved.port, saved.token);
                ui.post(() -> reply.success(status));
            } catch (IOException error) {
                ui.post(() -> reply.failure(message(error)));
            }
        });
    }

    void probe(Consumer<Availability> reply) {
        workers.execute(() -> {
            Availability result;
            try {
                ConnectionCredentials saved = credentials();
                result = saved.port < 1 || saved.port > 65535 || !validToken(saved.token)
                        ? Availability.INVALID : probeHealth(saved);
            } catch (IOException error) {
                result = Availability.INVALID;
            }
            Availability availability = result;
            ui.post(() -> reply.accept(availability));
        });
    }

    private static Availability probeHealth(ConnectionCredentials saved) {
        try {
            HttpURLConnection connection = connect(saved.port, "/v1/orbita/health", saved.token, 2000);
            try {
                int status = connection.getResponseCode();
                if (status == 200) {
                    try (InputStream source = connection.getInputStream()) {
                        JSONObject health = new JSONObject(read(source));
                        return health.optBoolean("ready") && !health.optString("api_version").isEmpty()
                                ? Availability.ONLINE : Availability.INVALID;
                    }
                }
                if (status != 404) return Availability.INVALID;
            } finally {
                connection.disconnect();
            }
            handshake(saved.port, saved.token);
            return Availability.ONLINE;
        } catch (JSONException error) {
            return Availability.INVALID;
        } catch (IOException error) {
            return Availability.OFFLINE;
        }
    }

    synchronized void cancelPairing() { pairingRevision++; }

    synchronized boolean resetPairing() {
        cancelPairing();
        credential = null;
        return preferences.edit().remove("port").remove("bridge_token").commit();
    }

    private synchronized void savePairing(int revision, int port, String token)
            throws IOException, GeneralSecurityException {
        if (revision != pairingRevision) throw new IOException(localized(R.string.the_pairing_attempt_has_been_replaced));
        String saved = encrypt(token);
        if (!preferences.edit().putInt("port", port).putString("bridge_token", saved).commit())
            throw new IOException(localized(R.string.android_was_unable_to_save_the_connection));
        credential = token;
    }

    private static JSONObject handshake(int port, String token) throws IOException {
        if (port < 1 || port > 65535 || !validToken(token))
            throw new IOException(localized(R.string.invalid_saved_port_or_token));
        JSONObject status = post(port, token, "status", new JSONObject(), true);
        if (!status.optBoolean("ready") || status.optString("api_version").isEmpty())
            throw new IOException(localized(R.string.the_response_did_not_confirm_that_orbita));
        return status;
    }

    void request(String action, JSONObject payload, Reply reply) {
        workers.execute(() -> {
            try {
                JSONObject result = call(action, payload);
                ui.post(() -> reply.success(result));
            } catch (IOException error) {
                ui.post(() -> reply.failure(message(error)));
            }
        });
    }

    void openFile(JSONObject payload, Reply reply) {
        workers.execute(() -> {
            try {
                ConnectionCredentials saved = credentials();
                HttpURLConnection connection = connect(saved.port, "/v1/orbita/files.open", saved.token, 30_000);
                try {
                    sendJson(connection, payload);
                    if (connection.getResponseCode() != 200) readResponse(connection, false);
                    String filename = connection.getHeaderField("X-Orbita-Filename");
                    long size = connection.getContentLengthLong();
                    if (filename == null || size < 0) throw new IOException(localized(R.string.invalid_attachment));
                    String name = Uri.decode(filename);
                    String mime = connection.getContentType();
                    Uri uri;
                    try (InputStream stream = connection.getInputStream()) {
                        uri = OrbitAssistantViewWork.SharedAttachment.create(app, name, stream, size);
                    }
                    JSONObject result = OrbitAssistantView.json("uri", uri.toString(), "name", name,
                            "mime", mime == null ? "application/octet-stream" : mime);
                    ui.post(() -> reply.success(result));
                } finally {
                    connection.disconnect();
                }
            } catch (IOException error) {
                ui.post(() -> reply.failure(message(error)));
            }
        });
    }

    void importFiles(String workspace, String folder, List<Uri> sources, Reply reply) {
        workers.execute(() -> {
            int count = 0;
            JSONArray failures = new JSONArray();
            for (Uri uri : sources) {
                String name = OrbitAssistantDocuments.displayName(app.getContentResolver(), uri);
                try {
                    importFile(workspace, folder, name, uri);
                    count++;
                } catch (IOException | RuntimeException error) {
                    failures.put(name + " · " + message(error));
                }
            }
            JSONObject result = object("imported", count, "errors", failures);
            ui.post(() -> reply.success(result));
        });
    }

    private void importFile(String workspace, String folder, String name, Uri uri) throws IOException {
        if (!"content".equals(uri.getScheme())) throw new IOException(localized(R.string.chat_attachment_unreadable));
        ConnectionCredentials saved = credentials();
        String route = new Uri.Builder().encodedPath("/v1/orbita/files.import")
                .appendQueryParameter("workspace", workspace).appendQueryParameter("folder", folder)
                .appendQueryParameter("name", name).build().toString();
        AssetFileDescriptor descriptor = app.getContentResolver().openAssetFileDescriptor(uri, "r");
        if (descriptor == null) throw new IOException(localized(R.string.chat_attachment_unreadable));
        long length = descriptor.getLength();
        // The stream returned by createInputStream owns the descriptor.
        InputStream opened;
        try {
            opened = descriptor.createInputStream();
        } catch (IOException | RuntimeException error) {
            descriptor.close();
            throw error;
        }
        try (InputStream input = opened) {
            if (length >= 0) {
                upload(saved, route, input, length);
                return;
            }
            File temporary = File.createTempFile("orbita-import-", ".part", app.getCacheDir());
            try {
                try (FileOutputStream output = new FileOutputStream(temporary)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int count; (count = input.read(buffer)) != -1;) output.write(buffer, 0, count);
                }
                try (FileInputStream staged = new FileInputStream(temporary)) {
                    upload(saved, route, staged, temporary.length());
                }
            } finally {
                temporary.delete();
            }
        }
    }

    private static void upload(ConnectionCredentials saved, String route, InputStream input, long length)
            throws IOException {
        HttpURLConnection connection = connect(saved.port, route, saved.token, 30_000);
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(length);
            connection.setRequestProperty("Content-Type", "application/octet-stream");
            try (OutputStream output = connection.getOutputStream()) {
                byte[] buffer = new byte[64 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int read = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (read < 0) throw new IOException(localized(R.string.project_import_incomplete));
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
            }
            readResponse(connection, false);
        } finally {
            connection.disconnect();
        }
    }

    void chat(String action, JSONObject payload, ChatReply reply) {
        if ("chat.poll".equals(action)) {
            pollChat(payload.optString("id"), 0, "", 0, reply);
            return;
        }
        request(action, payload, new Reply() {
            @Override public void success(JSONObject result) {
                reply.started(result);
                String id = result.optString("id");
                if (id.isEmpty()) {
                    reply.failure(localized(R.string.the_bridge_did_not_return_the_identification));
                    return;
                }
                pollChat(id, 0, "", 0, reply);
            }
            @Override public void failure(String message) { reply.failure(message); }
        });
    }

    private void pollChat(String id, long previousSequence, String previousText, int failures, ChatReply reply) {
        workers.schedule(() -> {
            try {
                JSONObject result = call("chat.poll", object("id", id, "after", previousSequence));
                JSONArray events = result.optJSONArray("events");
                long sequence = previousSequence;
                for (int index = 0; events != null && index < events.length(); index++) {
                    JSONObject event = events.optJSONObject(index);
                    if (event != null) sequence = Math.max(sequence, event.optLong("seq"));
                }
                String text = result.optString("text", previousText);
                if (text.startsWith(previousText) && text.length() > previousText.length())
                    ui.post(() -> reply.delta(text.substring(previousText.length())));
                switch (result.optString("state")) {
                    case "completed":
                    case "done":
                    case "succeeded":
                    case "success":
                    case "cancelled":
                    case "canceled":
                    case "rejected":
                        ui.post(() -> reply.success(result));
                        return;
                    case "failed":
                    case "error":
                    case "interrupted":
                        ui.post(() -> {
                            reply.progress(result);
                            reply.failure(result.optString("error", localized(R.string.conversation_interrupted)));
                        });
                        return;
                    default:
                        ui.post(() -> reply.progress(result));
                        pollChat(id, sequence, text, 0, reply);
                }
            } catch (IOException error) {
                if (failures < 2) pollChat(id, previousSequence, previousText, failures + 1, reply);
                else ui.post(() -> reply.failure(message(error)));
            }
        }, failures == 0 ? 330 : 1500, TimeUnit.MILLISECONDS);
    }

    void audio(String text, AudioReply reply) {
        workers.execute(() -> {
            File file = null;
            try {
                String clean = text == null ? "" : text.trim();
                if (clean.length() > 7000) clean = clean.substring(0, 7000);
                JSONObject result = call("voice", object("text", clean));
                String route = result.optString("audio_url");
                if (!route.matches("/v1/orbita/audio/[A-Za-z0-9_-]+"))
                    throw new IOException(localized(R.string.the_bridge_did_not_deliver_the_audio));
                ConnectionCredentials saved = credentials();
                HttpURLConnection connection = connect(saved.port, route, saved.token, 30_000);
                try {
                    int status = connection.getResponseCode();
                    if (status != 200) throw new IOException(localized(R.string.failed_to_load_audio_http) + status + ").");
                    file = File.createTempFile("orbita-voice-", ".mp3", app.getCacheDir());
                    try (InputStream input = connection.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
                        transfer(input, out, MAX_AUDIO);
                    }
                    if (file.length() == 0) throw new IOException(localized(R.string.the_audio_returned_empty));
                } finally {
                    connection.disconnect();
                }
                File ready = file;
                ui.post(() -> reply.success(ready));
            } catch (IOException error) {
                if (file != null) file.delete();
                ui.post(() -> reply.failure(message(error)));
            }
        });
    }

    private JSONObject call(String action, JSONObject payload) throws IOException {
        ConnectionCredentials saved = credentials();
        return post(saved.port, saved.token, action, payload, false);
    }

    private static JSONObject post(int port, String token, String action, JSONObject payload, boolean handshake)
            throws IOException {
        if (!action.matches("[a-z][a-z0-9_.]{0,70}")) throw new IOException(localized(R.string.invalid_action));
        int timeout;
        switch (action) {
            case "voice": timeout = 125_000; break;
            case "status": timeout = 3500; break;
            case "chat.folders": timeout = 30_000; break;
            case "codex.quotas":
            case "codex.login.start":
            case "google.reasoning":
            case "providers.reasoning":
            case "google.models":
            case "google.quotas":
            case "providers.fetch_models":
            case "models_dev.sync":
            case "models_dev.providers":
            case "chat.compact":
            case "workspace.git.sync": timeout = 75_000; break;
            case "workspace.git.commit": timeout = 55_000; break;
            default: timeout = 15_000; break;
        }
        HttpURLConnection connection = connect(port, "/v1/orbita/" + action, token, timeout);
        try {
            sendJson(connection, payload);
            return readResponse(connection, handshake);
        } finally {
            connection.disconnect();
        }
    }

    private static void sendJson(HttpURLConnection connection, JSONObject payload) throws IOException {
        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        try (OutputStream output = connection.getOutputStream()) { output.write(body); }
    }

    private static JSONObject readResponse(HttpURLConnection connection, boolean handshake) throws IOException {
        int status = connection.getResponseCode();
        try (InputStream source = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
            JSONObject result = new JSONObject(read(source));
            if ((handshake ? status != 200 : status < 200 || status >= 300)
                    || (result.has("ok") && !result.optBoolean("ok", true))) {
                JSONObject error = result.optJSONObject("error");
                String fallback = status == 401 ? localized(R.string.bridge_token_rejected) : localized(R.string.bridge_failure_http) + status + ").";
                throw new IOException(error == null ? result.optString("error", fallback) : error.optString("message", fallback));
            }
            JSONObject value = result.optJSONObject("result");
            return value == null ? result : value;
        } catch (JSONException error) {
            throw new IOException(status == 401 ? localized(R.string.bridge_token_rejected) : localized(R.string.invalid_bridge_response_http) + status + ").");
        }
    }

    private static HttpURLConnection connect(int port, String path, String token, int timeout) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL("http", "127.0.0.1", port, path).openConnection(java.net.Proxy.NO_PROXY);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(2500);
        connection.setReadTimeout(timeout);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        return connection;
    }

    private static final class ConnectionCredentials {
        final int port;
        final String token;

        ConnectionCredentials(int port, String token) {
            this.port = port;
            this.token = token;
        }
    }

    private synchronized ConnectionCredentials credentials() throws IOException {
        try {
            return new ConnectionCredentials(port(), token());
        } catch (ClassCastException error) {
            throw new IOException(localized(R.string.the_bridge_s_saved_credentials_are_invalid));
        }
    }

    private String token() throws IOException {
        if (credential != null) return credential;
        String stored = preferences.getString("bridge_token", null);
        if (stored == null) throw new IOException(localized(R.string.connect_orbita_bridge_in_settings));
        try {
            byte[] blob = Base64.decode(stored, Base64.NO_WRAP);
            if (blob.length < 29) throw new GeneralSecurityException(localized(R.string.invalid_token));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, blob, 0, 12));
            credential = new String(cipher.doFinal(blob, 12, blob.length - 12), StandardCharsets.UTF_8);
            return credential;
        } catch (GeneralSecurityException | IllegalArgumentException error) {
            throw new IOException(localized(R.string.connect_the_bridge_again_android_was_unable));
        }
    }

    private String encrypt(String text) throws GeneralSecurityException, IOException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        if (iv.length != 12) throw new GeneralSecurityException(localized(R.string.invalid_vector));
        byte[] encrypted = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
        byte[] blob = java.util.Arrays.copyOf(iv, iv.length + encrypted.length);
        System.arraycopy(encrypted, 0, blob, iv.length, encrypted.length);
        return Base64.encodeToString(blob, Base64.NO_WRAP);
    }

    private static SecretKey key() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey existing = (SecretKey) store.getKey(KEY_ALIAS, null);
        if (existing != null) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    static JSONObject object(Object... entries) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < entries.length; i += 2) result.put((String) entries[i], entries[i + 1]);
        } catch (JSONException error) { throw new IllegalArgumentException(error); }
        return result;
    }

    static String read(InputStream input) throws IOException {
        if (input == null) return "{}";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        transfer(input, output, MAX_JSON);
        return output.toString("UTF-8");
    }

    private static void transfer(InputStream input, java.io.OutputStream output, int maximum) throws IOException {
        byte[] buffer = new byte[8192];
        int total = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            total += count;
            if (total > maximum) throw new IOException(localized(R.string.response_exceeds_orbita_limit));
            output.write(buffer, 0, count);
        }
    }

    private static String message(Exception error) {
        if (error instanceof java.net.ConnectException || error instanceof java.net.NoRouteToHostException)
            return localized(R.string.termux_bridge_is_offline);
        if (error instanceof java.net.SocketTimeoutException) return localized(R.string.the_bridge_was_slow_to_respond);
        return error.getMessage() == null ? localized(R.string.connection_to_orbita_failed) : error.getMessage();
    }
}
