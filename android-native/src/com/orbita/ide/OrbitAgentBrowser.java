package com.orbita.ide;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Bundle;
import android.os.Parcel;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Gravity;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantView.CHAT_ACCENT;
import static com.orbita.ide.OrbitAssistantView.CHAT_CANVAS;
import static com.orbita.ide.OrbitAssistantView.CHAT_SURFACE;
import static com.orbita.ide.OrbitAssistantView.CHAT_SELECTED;
import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

final class OrbitAgentBrowser {
    private final Activity activity;
    private final OrbitAssistantViewVisual ui;
    private final SharedPreferences saved;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Session> sessions = new LinkedHashMap<>(4, .75f, true);
    private final String script;
    private FrameLayout viewer;
    private Session shown;

    OrbitAgentBrowser(Activity activity, OrbitAssistantViewVisual ui) {
        this.activity = activity;
        this.ui = ui;
        saved = activity.getSharedPreferences("agent_browser", Context.MODE_PRIVATE);
        CookieManager.getInstance().setAcceptCookie(activity
                .getSharedPreferences("orbita_browser_settings", Context.MODE_PRIVATE).getBoolean("accept_cookies", true));
        try (InputStream input = activity.getResources().openRawResource(R.raw.browser_tools);
             ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096];
            int count;
            while ((count = input.read(chunk)) != -1) buffer.write(chunk, 0, count);
            script = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        } catch (java.io.IOException error) {
            throw new IllegalStateException("Unable to read browser tools.", error);
        }
    }

    boolean hasSession(String conversation) {
        return !conversation.isEmpty() && (sessions.containsKey(conversation) || saved.contains(conversation));
    }

    String site(String conversation) {
        Session session = sessions.get(conversation);
        if (session != null) return Uri.parse(session.url).getHost();
        try {
            return Uri.parse(new JSONObject(saved.getString(conversation, "{}")).optString("url")).getHost();
        } catch (org.json.JSONException invalidState) {
            return null;
        }
    }

    Bitmap preview(String conversation) {
        Session session = sessions.get(conversation);
        if (session == null || session.loading || session.url.isEmpty()) return null;
        if (session.preview != null) return session.preview;
        int width = session.web.getWidth();
        int height = session.web.getHeight();
        if (width <= 0 || height <= 0) return null;
        float scale = Math.min(1f, 360f / width);
        Bitmap preview = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.min(480, Math.round(height * scale))), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(preview);
        canvas.drawColor(Color.WHITE);
        canvas.scale(scale, scale);
        canvas.translate(-session.web.getScrollX(), -session.web.getScrollY());
        try {
            session.web.draw(canvas);
        } catch (RuntimeException unavailable) {
            preview.recycle();
            return null;
        }
        session.preview = preview;
        return preview;
    }

    void show(String conversation) {
        try {
            Session session = find(conversation);
            if (session != null && !activity.isFinishing() && !activity.isDestroyed()) show(session);
        } catch (Exception ignored) {
            // Invalid saved browser data has already been cleared.
        }
    }

    void dispose() {
        minimize();
        for (Session session : sessions.values()) {
            session.save();
            session.destroy();
        }
        sessions.clear();
    }

    void run(String conversation, String action, JSONObject args, Consumer<JSONObject> callback) {
        try {
            if (conversation.isEmpty() || args == null) throw new IllegalArgumentException("Missing browser session context.");
            Session session = find(conversation);
            String expected = args.optString("session_id");
            if (!expected.isEmpty() && (session == null || !session.id.equals(expected))) {
                throw new IllegalArgumentException("That browser session is no longer active.");
            }
            if ("status".equals(action) && session == null) {
                callback.accept(json("state", "closed"));
                return;
            }
            if ("close".equals(action)) {
                if (expected.isEmpty()) throw new IllegalArgumentException("Specify the exact browser session.");
                sessions.remove(conversation);
                saved.edit().remove(conversation).apply();
                session.destroy();
                callback.accept(json("state", "closed", "session_id", expected));
                return;
            }
            String target = null;
            if ("search".equals(action)) {
                String query = args.optString("query").trim();
                if (query.isEmpty() || query.length() > 1000) throw new IllegalArgumentException("Invalid search query.");
                target = Uri.parse("https://www.google.com/search").buildUpon().appendQueryParameter("q", query).build().toString();
            } else if ("open".equals(action) || "navigate".equals(action)) {
                target = args.optString("url");
                if (!allowedUrl(target)) throw new IllegalArgumentException("Enter an absolute HTTPS URL.");
            }
            if (session == null) {
                if (!"open".equals(action) && !"search".equals(action)) throw new IllegalArgumentException("Open a browser session first.");
                session = create(conversation, UUID.randomUUID().toString());
            }
            if (session.operation != null) throw new IllegalStateException("The browser is still processing a command.");
            if ("status".equals(action)) {
                callback.accept(session.report());
                return;
            }
            if (session.userControl && !"close".equals(action)) {
                throw new IllegalStateException("The user currently controls the browser.");
            }
            if (!"open".equals(action) && !"search".equals(action) && expected.isEmpty()) {
                throw new IllegalArgumentException("Specify the exact browser session.");
            }

            Session browser = session;
            Operation operation = new Operation(browser, callback);
            browser.operation = operation;
            browser.updateViewer();
            main.postDelayed(operation.timeout, 27000);
            if (target != null && target.equals(browser.url) && browser.error == null
                    && (browser.pageStarted.isEmpty() || target.equals(browser.pageStarted))) {
                browser.whenReady(operation, () -> {
                    if ("search".equals(action)) browser.evaluate(operation, "observe", json(), operation::finish);
                    else operation.finish(browser.report());
                });
            } else if (target != null) {
                browser.load(target, operation, "search".equals(action));
            } else if ("history".equals(action)) {
                int delta = args.optInt("delta");
                if (delta == 0 || delta < -10 || delta > 10 || !browser.web.canGoBackOrForward(delta)) {
                    operation.fail("That history entry is unavailable.");
                } else {
                    browser.navigation(operation, false, () -> browser.web.goBackOrForward(delta));
                }
            } else if ("reload".equals(action)) {
                browser.navigation(operation, false, browser.web::reload);
            } else {
                browser.whenReady(operation, () -> browser.pageAction(operation, action, args));
            }
        } catch (RuntimeException error) {
            callback.accept(json("state", "failed", "error", error.getMessage()));
        }
    }

    private Session find(String conversation) {
        Session live = sessions.get(conversation);
        if (live != null) return live;
        String value = saved.getString(conversation, "");
        if (value.isEmpty()) return null;
        try {
            JSONObject record = new JSONObject(value);
            String url = record.getString("url");
            String id = record.getString("id");
            if (!allowedUrl(url) || id.isEmpty()) throw new IllegalArgumentException("Invalid saved browser session.");
            Session session = create(conversation, id);
            session.url = url;
            session.restoreScroll = record.optInt("scroll");
            session.loading = true;
            if (!session.restoreHistory(record.optString("history"))) {
                session.web.loadUrl(url);
            }
            return session;
        } catch (Exception failure) {
            return null;
        }
    }

    private Session create(String conversation, String id) {
        if (sessions.size() >= 3) {
            String evict = null;
            for (Map.Entry<String, Session> entry : sessions.entrySet()) {
                if (entry.getValue().operation == null && entry.getValue() != shown) {
                    evict = entry.getKey();
                    break;
                }
            }
            if (evict == null) throw new IllegalStateException("Other browser sessions are busy.");
            Session evicted = sessions.remove(evict);
            evicted.save();
            evicted.destroy();
        }
        Session session = new Session(conversation, id);
        sessions.put(conversation, session);
        return session;
    }

    void showCookieSettings() {
        CookieManager cookies = CookieManager.getInstance();
        boolean allowed = cookies.acceptCookie();
        new OrbitAssistantSheet.Builder(ui)
                .setTitle(localized(R.string.agent_browser_cookies))
                .setMessage(localized(allowed ? R.string.agent_browser_cookies_allowed : R.string.agent_browser_cookies_blocked))
                .setIcons(new String[]{"settings", "trash"})
                .setItems(new String[]{
                        localized(allowed ? R.string.agent_browser_block_cookies : R.string.agent_browser_allow_cookies),
                        localized(R.string.agent_browser_clear_cookies)
                }, (dialog, index) -> {
                    if (index == 0) {
                        activity.getSharedPreferences("orbita_browser_settings", Context.MODE_PRIVATE)
                                .edit().putBoolean("accept_cookies", !allowed).apply();
                        cookies.setAcceptCookie(!allowed);
                    } else {
                        ui.confirm(localized(R.string.agent_browser_clear_cookies),
                                localized(R.string.agent_browser_clear_cookies_message),
                                localized(R.string.agent_browser_clear_cookies), () ->
                                        cookies.removeAllCookies(removed -> {
                                            cookies.flush();
                                            android.widget.Toast.makeText(activity,
                                                    localized(R.string.agent_browser_cookies_cleared),
                                                    android.widget.Toast.LENGTH_SHORT).show();
                                        }));
                    }
                }).show();
    }

    private void show(Session session) {
        if (shown == session) return;
        minimize();
        FrameLayout root = activity.findViewById(android.R.id.content);
        if (root == null) return;
        if (activity instanceof MainActivity) ((MainActivity) activity).hideKeyboard();
        FrameLayout panel = new FrameLayout(activity);
        panel.setBackgroundColor(CHAT_CANVAS);
        panel.setClickable(true);

        LinearLayout bar = ui.row();
        ui.padding(bar, 8, 5);
        ui.add(bar, ui.iconButton("down", localized(R.string.agent_browser_minimize), 20, this::minimize), 44, 44);
        TextView address = ui.text("", 13, TEXT);
        address.setFontFeatureSettings("tnum");
        ui.single(address);
        address.setGravity(Gravity.CENTER_VERTICAL);
        ui.padding(address, 12, 0);
        address.setBackground(ui.background(CHAT_SURFACE, 12, BORDER));
        bar.addView(address, new LinearLayout.LayoutParams(0, ui.dp(38), 1));
        ui.add(bar, ui.iconButton("settings", localized(R.string.agent_browser_cookies), 18,
                this::showCookieSettings), 44, 44);

        LinearLayout controls = ui.row();
        ui.padding(controls, 10, 4);
        View back = ui.iconButton("arrow_left", localized(R.string.back), 17, () -> {
            if (session.userControl && session.web.canGoBack()) session.web.goBack();
        });
        View forward = ui.iconButton("arrow_right", localized(R.string.agent_browser_forward), 17, () -> {
            if (session.userControl && session.web.canGoForward()) session.web.goForward();
        });
        View refresh = ui.iconButton("sync", localized(R.string.refresh), 17, () -> {
            if (session.userControl) session.web.reload();
        });
        View[] navigation = {back, forward, refresh};
        for (View button : navigation) ui.add(controls, button, 42, 44);
        ui.flex(controls, new View(activity));
        TextView control = ui.pill("", "device", true, () -> {});
        ui.add(controls, control, WRAP, 38);
        session.refreshViewerControls = () -> {
            boolean manual = session.userControl;
            back.setEnabled(manual && session.web.canGoBack());
            forward.setEnabled(manual && session.web.canGoForward());
            refresh.setEnabled(manual);
            for (View button : navigation) button.setAlpha(button.isEnabled() ? 1f : .42f);
            control.setText(localized(manual ? R.string.agent_browser_return : R.string.agent_browser_takeover));
            control.setSelected(manual);
            control.setBackground(ui.ripple(manual ? CHAT_SELECTED : CHAT_ACCENT, 10, manual ? BORDER : 0));
            control.setTextColor(manual ? TEXT : CHAT_CANVAS);
            android.graphics.drawable.Drawable icon = control.getCompoundDrawablesRelative()[0];
            if (icon != null) icon.setTint(manual ? TEXT : CHAT_CANVAS);
            control.setEnabled(manual || session.operation == null);
        };
        control.setOnClickListener(view -> {
            if (session.operation != null && !session.userControl) return;
            session.userControl = !session.userControl;
            session.updateViewer();
        });

        panel.addView(bar, new FrameLayout.LayoutParams(MATCH, ui.dp(54), Gravity.TOP));
        panel.addView(controls, new FrameLayout.LayoutParams(MATCH, ui.dp(54), Gravity.BOTTOM));
        root.addView(panel, new FrameLayout.LayoutParams(MATCH, MATCH));
        viewer = panel;
        shown = session;
        session.address = address;
        session.address.setSelected(true);

        FrameLayout.LayoutParams page = new FrameLayout.LayoutParams(MATCH, MATCH);
        page.setMargins(ui.dp(9), ui.dp(54), ui.dp(9), ui.dp(54));
        session.host.setLayoutParams(page);
        session.host.setBackground(ui.background(CHAT_SURFACE, 12, BORDER));
        session.host.setClipToOutline(true);
        session.host.setTranslationX(0);
        session.host.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        session.host.bringToFront();
        session.updateViewer();
        session.web.invalidate();
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            panel.setAlpha(0f);
            panel.animate().alpha(1f).setDuration(180).start();
            session.host.setAlpha(0f);
            session.host.setTranslationY(ui.dp(22));
            session.host.animate().alpha(1f).translationY(0f).setDuration(380)
                    .setInterpolator(OrbitAssistantViewVisual.SPRING_SNAPPY).start();
        }
    }

    boolean minimize() {
        Session session = shown;
        if (session == null) return false;
        FrameLayout panel = viewer;
        shown = null;
        viewer = null;
        session.address = null;
        session.refreshViewerControls = null;
        session.userControl = false;
        session.save();
        session.placeOffscreen();
        if (panel != null && panel.getParent() instanceof ViewGroup) {
            ((ViewGroup) panel.getParent()).removeView(panel);
        }
        return true;
    }

    private static boolean allowedUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535 && value.length() <= 4096;
        } catch (IllegalArgumentException badUrl) {
            return false;
        }
    }

    private final class Operation {
        final Session session;
        final Consumer<JSONObject> callback;
        final Runnable timeout = this::onTimeout;
        Runnable ready;

        Operation(Session session, Consumer<JSONObject> callback) {
            this.session = session;
            this.callback = callback;
        }

        void onTimeout() {
            if (!active()) return;
            if (session.loading) {
                session.web.stopLoading();
                session.loadFailed(localized(R.string.browser_page_timeout));
            }
            if (active()) fail(localized(R.string.browser_page_timeout));
        }

        boolean active() { return session.operation == this && !session.destroyed; }

        void finish(JSONObject result) {
            if (!active()) return;
            main.removeCallbacks(timeout);
            session.operation = null;
            session.updateViewer();
            callback.accept(result);
        }

        void fail(String message) { finish(json("state", "failed", "error", message, "session_id", session.id)); }
    }

    private final class Session {
        final String conversation;
        final String id;
        final String stateKey = "__orbita_" + UUID.randomUUID().toString().replace("-", "");
        final WebView web;
        final Runnable savePosition = this::save;
        final FrameLayout host;
        String url = "";
        int restoreScroll = -1;
        String pageStarted = "";
        String coordinateScope;
        String viewport;
        boolean reviewCapture;
        String error;
        long document;
        boolean loading;
        boolean destroyed;
        boolean userControl;
        boolean injectedTouch;
        TextView address;
        final TextView pageStatus;
        Runnable refreshViewerControls;
        Bitmap preview;
        Operation operation;

        Session(String conversation, String id) {
            this.conversation = conversation;
            this.id = id;
            host = new FrameLayout(activity);
            host.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            web = new WebView(activity);
            host.addView(web, new FrameLayout.LayoutParams(MATCH, MATCH));
            pageStatus = ui.text("", 13, MUTED);
            pageStatus.setGravity(Gravity.CENTER);
            pageStatus.setBackgroundColor(CHAT_SURFACE);
            pageStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            pageStatus.setVisibility(View.GONE);
            host.addView(pageStatus, new FrameLayout.LayoutParams(MATCH, ui.dp(32), Gravity.TOP));
            web.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
                if (!loading && !destroyed) {
                    main.removeCallbacks(savePosition);
                    main.postDelayed(savePosition, 650);
                }
            });
            web.setOnTouchListener((view, event) -> shown == this && !userControl && !injectedTouch);
            web.getSettings().setAllowFileAccess(false);
            web.getSettings().setAllowContentAccess(false);
            web.getSettings().setJavaScriptEnabled(true);
            web.getSettings().setDomStorageEnabled(true);
            web.getSettings().setBuiltInZoomControls(true);
            web.getSettings().setDisplayZoomControls(false);
            web.getSettings().setMediaPlaybackRequiresUserGesture(true);
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return !allowedUrl(request.getUrl().toString());
                }

                @Override public void onPageStarted(WebView view, String target, Bitmap favicon) {
                    document++;
                    preview = null;
                    coordinateScope = null;
                    pageStarted = target;
                    loading = true;
                    error = null;
                    updateViewer();
                }

                @Override public void onPageFinished(WebView view, String target) {
                    if (!target.equals(view.getUrl()) || !allowedUrl(target)
                            || (!pageStarted.isEmpty() && !target.equals(pageStarted))) return;
                    loading = false;
                    if (error == null) {
                        url = target;
                        save();
                    }
                    if (restoreScroll >= 0 && error == null) {
                        int y = restoreScroll;
                        restoreScroll = -1;
                        web.post(() -> { if (!destroyed && target.equals(web.getUrl())) web.scrollTo(0, y); });
                    }
                    updateViewer();
                    ready();
                }

                @Override public void doUpdateVisitedHistory(WebView view, String target, boolean reload) {
                    if (!loading && allowedUrl(target)) {
                        url = target;
                        preview = null;
                        coordinateScope = null;
                        save();
                    }
                }

                @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError failure) {
                    if (request.isForMainFrame()) loadFailed(failure.getDescription().toString());
                }

                @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse failure) {
                    if (request.isForMainFrame()) loadFailed("HTTP " + failure.getStatusCode());
                }

                @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                    if (operation != null) operation.fail("Android ended the browser renderer.");
                    sessions.remove(conversation);
                    destroy();
                    return true;
                }
            });
            FrameLayout root = activity.findViewById(android.R.id.content);
            root.addView(host, 0, new FrameLayout.LayoutParams(MATCH, MATCH));
            placeOffscreen();
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            int height = Math.max(1, activity.getResources().getDisplayMetrics().heightPixels
                    - Math.round(96 * activity.getResources().getDisplayMetrics().density));
            web.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            web.layout(0, 0, width, height);
        }

        void placeOffscreen() {
            int width = activity.getResources().getDisplayMetrics().widthPixels;
            host.setLayoutParams(new FrameLayout.LayoutParams(MATCH, MATCH));
            host.animate().cancel();
            host.setAlpha(1f);
            host.setTranslationY(0);
            host.setTranslationX(-width - 1f);
            host.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            pageStatus.setVisibility(View.GONE);
        }

        void updateViewer() {
            if (shown != this) return;
            String current = loading && !pageStarted.isEmpty() ? pageStarted : url;
            String domain = Uri.parse(current).getHost();
            address.setText(domain == null ? current : domain);
            address.setContentDescription(current);
            pageStatus.setText(loading ? localized(R.string.loading) : error);
            boolean showStatus = loading || error != null;
            boolean wasVisible = pageStatus.getVisibility() == View.VISIBLE;
            pageStatus.setVisibility(showStatus ? View.VISIBLE : View.GONE);
            if (showStatus && !wasVisible) ui.reveal(pageStatus, -5, 0);
            refreshViewerControls.run();
        }

        boolean restoreHistory(String encoded) {
            if (encoded.isEmpty() || encoded.length() > 350000) return false;
            Parcel parcel = Parcel.obtain();
            try {
                byte[] data = Base64.decode(encoded, Base64.DEFAULT);
                parcel.unmarshall(data, 0, data.length);
                parcel.setDataPosition(0);
                Bundle bundle = parcel.readBundle(WebView.class.getClassLoader());
                return bundle != null && web.restoreState(bundle) != null;
            } catch (RuntimeException invalidHistory) {
                return false;
            } finally {
                parcel.recycle();
            }
        }

        void save() {
            if (!allowedUrl(url) || error != null || loading) return;
            JSONObject record = json("id", id, "url", url, "scroll", web.getScrollY());
            Parcel parcel = Parcel.obtain();
            try {
                Bundle bundle = new Bundle();
                if (web.saveState(bundle) != null) {
                    parcel.writeBundle(bundle);
                    if (parcel.dataSize() <= 250000) {
                        record.put("history", Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP));
                    }
                }
            } catch (Exception ignored) {
                // The URL and scroll position remain available when history cannot be saved.
            } finally {
                parcel.recycle();
            }
            saved.edit().putString(conversation, record.toString()).apply();
            CookieManager.getInstance().flush();
            updateViewer();
        }

        void destroy() {
            if (operation != null) operation.fail("The browser session was closed.");
            destroyed = true;
            main.removeCallbacks(savePosition);
            if (shown == this) minimize();
            host.removeView(web);
            if (host.getParent() instanceof ViewGroup) ((ViewGroup) host.getParent()).removeView(host);
            web.stopLoading();
            web.destroy();
        }

        JSONObject report() {
            return json("state", "ok", "session_id", id, "url", url,
                    "title", web.getTitle(), "loading", loading, "control", userControl ? "user" : "agent");
        }

        void load(String target, Operation command, boolean observe) {
            navigation(command, observe, () -> web.loadUrl(target));
        }

        void navigation(Operation command, boolean observe, Runnable navigate) {
            coordinateScope = null;
            error = null;
            loading = true;
            pageStarted = "";
            command.ready = () -> {
                if (observe) evaluate(command, "observe", json(), command::finish);
                else command.finish(report());
            };
            navigate.run();
        }

        void loadFailed(String failure) {
            error = failure;
            loading = false;
            updateViewer();
            ready();
        }

        void ready() {
            Operation command = operation;
            if (command == null || command.ready == null) return;
            Runnable action = command.ready;
            command.ready = null;
            if (error != null) command.fail(error);
            else action.run();
        }

        void whenReady(Operation command, Runnable action) {
            if (!command.active()) return;
            if (loading) command.ready = action;
            else if (error != null) command.fail(error);
            else action.run();
        }

        void evaluate(Operation command, String action, JSONObject args, Consumer<JSONObject> result) {
            if (!command.active()) return;
            String source = "(" + script + ")(" + JSONObject.quote(action) + "," + args + "," + JSONObject.quote(stateKey) + ")";
            web.evaluateJavascript(source, raw -> {
                if (!command.active()) return;
                try {
                    Object parsed = new JSONTokener(raw == null ? "null" : raw).nextValue();
                    if (!(parsed instanceof JSONObject)) {
                        command.fail("The page changed before the browser could read it.");
                        return;
                    }
                    JSONObject data = (JSONObject) parsed;
                    if (data.has("error")) {
                        command.fail(data.optString("error"));
                        return;
                    }
                    data.put("state", "ok");
                    data.put("session_id", id);
                    data.put("document", id + "/" + document);
                    data.put("url", web.getUrl());
                    result.accept(data);
                } catch (Exception failure) {
                    command.fail("The browser returned an invalid page result.");
                }
            });
        }

        void pageAction(Operation command, String action, JSONObject args) {
            switch (action) {
                case "wait":
                    int delay = args.optInt("delay_ms", -1);
                    if (delay >= 0 && delay <= 25000 && !args.has("text") && !args.has("ref")) {
                        main.postDelayed(() -> command.finish(report()), delay);
                    } else if (delay != -1 || args.has("text") == args.has("ref")) {
                        command.fail("Specify a delay, page text or an element state.");
                    } else {
                        long deadline = SystemClock.uptimeMillis() + Math.max(1, Math.min(25000, args.optInt("timeout_ms", 10000)));
                        waitFor(command, args, deadline);
                    }
                    break;
                case "capture":
                    evaluate(command, "info", json(), info -> capture(command, info, false));
                    break;
                case "capture_challenge":
                    if (!(id + "/" + document).equals(args.optString("expected_document"))) {
                        command.fail("Observe the current document before capture.");
                    } else {
                        evaluate(command, action, args, info -> capture(command, info, true));
                    }
                    break;
                case "click_at":
                case "pointer_path":
                    evaluate(command, "info", json(), info -> pointer(command, action, args, info));
                    break;
                default:
                    evaluate(command, action, args, result -> {
                        if ("click".equals(action) || "press".equals(action) || args.optBoolean("submit")) {
                            main.postDelayed(() -> whenReady(command, () -> command.finish(report())), 350);
                        } else command.finish(result);
                    });
            }
        }

        void waitFor(Operation command, JSONObject args, long deadline) {
            whenReady(command, () -> evaluate(command, "wait", args, result -> {
                if (result.optBoolean("ready")) command.finish(result);
                else if (SystemClock.uptimeMillis() >= deadline) command.fail("The condition did not become true in time.");
                else main.postDelayed(() -> waitFor(command, args, deadline), 200);
            }));
        }

        String fingerprint(JSONObject info) {
            return document + ":" + web.getWidth() + ":" + web.getHeight() + ":"
                    + info.optString("url") + ":" + info.optString("viewport");
        }

        void capture(Operation command, JSONObject info, boolean reviewOnly) {
            int width = web.getWidth(), height = web.getHeight();
            JSONObject css = info.optJSONObject("viewport");
            if (width <= 0 || height <= 0 || css == null || !(css.optDouble("width") > 0 && css.optDouble("height") > 0)) {
                command.fail("The browser viewport is unavailable.");
                return;
            }
            JSONObject region = info.optJSONObject("region");
            if (region == null) region = json("x", 0, "y", 0, "width", css.optDouble("width"), "height", css.optDouble("height"));
            double scaleX = width / css.optDouble("width"), scaleY = height / css.optDouble("height");
            double cropWidth = region.optDouble("width") * scaleX, cropHeight = region.optDouble("height") * scaleY;
            if (!(cropWidth > 0 && cropHeight > 0 && cropWidth <= width + .01 && cropHeight <= height + .01)) {
                command.fail("The captured region is outside the viewport.");
                return;
            }
            float resize = (float) Math.min(1, 720 / Math.max(cropWidth, cropHeight));
            Bitmap bitmap = Bitmap.createBitmap(Math.max(1, (int) Math.round(cropWidth * resize)),
                    Math.max(1, (int) Math.round(cropHeight * resize)), Bitmap.Config.ARGB_8888);
            try {
                Canvas canvas = new Canvas(bitmap);
                canvas.scale(resize, resize);
                canvas.translate((float) (-web.getScrollX() - region.optDouble("x") * scaleX),
                        (float) (-web.getScrollY() - region.optDouble("y") * scaleY));
                web.draw(canvas);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out);
                coordinateScope = UUID.randomUUID().toString();
                viewport = fingerprint(info);
                reviewCapture = reviewOnly;
                command.finish(json("state", "ok", "session_id", id, "url", url, "scope", coordinateScope,
                        "region", region, "manual_control_required", reviewOnly,
                        "image", json("mime", "image/jpeg", "data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))));
            } finally {
                bitmap.recycle();
            }
        }

        void pointer(Operation command, String action, JSONObject args, JSONObject info) {
            if (coordinateScope == null || !coordinateScope.equals(args.optString("scope"))
                    || !fingerprint(info).equals(viewport)) {
                command.fail("Capture the current viewport before using coordinates.");
                return;
            }
            if (reviewCapture) {
                command.fail("Use manual control in the browser for verification.");
                return;
            }
            JSONArray points = "click_at".equals(action) ? new JSONArray().put(args) : args.optJSONArray("points");
            String gesture = "click_at".equals(action) ? "click" : args.optString("action");
            JSONObject css = info.optJSONObject("viewport");
            if (points == null || points.length() == 0 || points.length() > 256 || css == null
                    || ("click".equals(gesture) && points.length() != 1)
                    || ("drag".equals(gesture) && points.length() < 2)
                    || (!"click".equals(gesture) && !"drag".equals(gesture) && !"hover".equals(gesture))) {
                command.fail("Invalid viewport gesture.");
                return;
            }
            double width = css.optDouble("width"), height = css.optDouble("height");
            float[] x = new float[points.length()], y = new float[points.length()];
            for (int i = 0; i < points.length(); i++) {
                JSONObject point = points.optJSONObject(i);
                double px = point == null ? Double.NaN : point.optDouble("x");
                double py = point == null ? Double.NaN : point.optDouble("y");
                if (!(px >= 0 && py >= 0 && px < width && py < height)) {
                    command.fail("The point lies outside the captured viewport.");
                    return;
                }
                x[i] = (float) (px * web.getWidth() / width);
                y[i] = (float) (py * web.getHeight() / height);
            }
            long now = SystemClock.uptimeMillis();
            if ("hover".equals(gesture)) {
                for (int i = 0; i < x.length; i++) touch(now, MotionEvent.ACTION_HOVER_MOVE, x[i], y[i]);
            } else {
                touch(now, MotionEvent.ACTION_DOWN, x[0], y[0]);
                for (int i = 1; i < x.length; i++) touch(now, MotionEvent.ACTION_MOVE, x[i], y[i]);
                touch(now, MotionEvent.ACTION_UP, x[x.length - 1], y[y.length - 1]);
            }
            coordinateScope = null;
            main.postDelayed(() -> whenReady(command, () -> command.finish(report())), 350);
        }

        void touch(long start, int action, float x, float y) {
            MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0);
            injectedTouch = true;
            try {
                if (action == MotionEvent.ACTION_HOVER_MOVE) {
                    event.setSource(InputDevice.SOURCE_MOUSE);
                    web.dispatchGenericMotionEvent(event);
                } else web.dispatchTouchEvent(event);
            } finally {
                injectedTouch = false;
                event.recycle();
            }
        }
    }
}
