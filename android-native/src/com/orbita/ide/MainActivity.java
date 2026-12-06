package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.app.Activity;
import android.animation.ValueAnimator;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

public class MainActivity extends Activity {
    @Override protected void attachBaseContext(android.content.Context base) {
        android.content.res.Configuration config = new android.content.res.Configuration(base.getResources().getConfiguration());
        config.setLocales(new android.os.LocaleList(java.util.Locale.ENGLISH));
        super.attachBaseContext(base.createConfigurationContext(config));
    }

    private static final class PanelEntry {
        final String scene;
        final View view;

        PanelEntry(String scene, View view) {
            this.scene = scene;
            this.view = view;
        }
    }

    final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private OrbitAssistantController assistant;
    private OrbitOnboarding onboarding;
    private OrbitOnboardingView onboardingView;
    private OrbitBridgeRecovery bridgeRecovery;
    private OrbitSplashOverlay splashOverlay;
    private boolean showingOnboarding;
    private boolean resumed;
    private final ArrayDeque<PanelEntry> stack = new ArrayDeque<>();
    private Toast activeToast;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        OrbitStrings.initialize(this);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root = new FrameLayout(this);
        root.setBackgroundColor(OrbitAssistantViewVisual.BG);
        setContentView(root);
        onboarding = new OrbitOnboarding(this, (state, installed, message) -> {
            if (isDestroyed()) return;
            if (showingOnboarding) onboardingView.render(state, installed, message);
            else if (state == OrbitOnboarding.State.PAIRED) {
                assistant.bridgeRecovered();
                bridgeRecovery.checkSoon();
                toast(message);
            } else if (state == OrbitOnboarding.State.ERROR) toast(message);
        });
        onboardingView = new OrbitOnboardingView(this, onboarding);
        bridgeRecovery = new OrbitBridgeRecovery(this,
                () -> !showingOnboarding,
                () -> {
                    if (!showingOnboarding && assistant != null) assistant.bridgeRecovered();
                });
        if (onboarding.completedBefore()) {
            openIde(false);
            handlePairIntent(getIntent());
        } else if (!handlePairIntent(getIntent())) {
            showOnboarding();
            onboarding.checkSaved(false);
        }
        if (savedInstanceState == null) {
            attachSplashOverlay();
        }
    }

    private void attachSplashOverlay() {
        if (splashOverlay != null) splashOverlay.cancel();
        splashOverlay = new OrbitSplashOverlay(this, this::animateContentReveal, () -> splashOverlay = null);
        root.addView(splashOverlay, new FrameLayout.LayoutParams(-1, -1));
        splashOverlay.bringToFront();
        splashOverlay.start();
    }

    private void animateContentReveal() {
        if (isDestroyed() || !ValueAnimator.areAnimatorsEnabled()) return;
        View target = activeContentView();
        if (target == null) return;
        float offset = 22f * getResources().getDisplayMetrics().density;
        target.animate().cancel();
        target.setScaleX(0.965f);
        target.setScaleY(0.965f);
        target.setTranslationY(offset);
        target.setAlpha(0.72f);
        target.animate()
                .scaleX(1f).scaleY(1f).translationY(0f).alpha(1f)
                .setDuration(440L)
                .setInterpolator(OrbitAssistantViewVisual.SPRING_SNAPPY)
                .start();
    }

    private View activeContentView() {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child != splashOverlay) return child;
        }
        return null;
    }

    private void setRootContent(View view) {
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            View child = root.getChildAt(i);
            if (child != splashOverlay) {
                root.removeViewAt(i);
            }
        }
        if (view != null) {
            if (view.getParent() instanceof ViewGroup) {
                ((ViewGroup) view.getParent()).removeView(view);
            }
            root.addView(view, 0, new FrameLayout.LayoutParams(-1, -1));
        }
        if (splashOverlay != null && splashOverlay.getParent() == root) {
            splashOverlay.bringToFront();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!handlePairIntent(intent) && showingOnboarding) onboarding.refresh();
    }

    private boolean handlePairIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())
                || !OrbitOnboarding.isPairLink(intent.getData())) return false;
        if (showingOnboarding || !onboarding.completedBefore()) {
            showOnboarding();
            onboardingView.receivingLink();
        }
        onboarding.receive(intent.getData());
        setIntent(new Intent(Intent.ACTION_MAIN));
        return true;
    }

    void openOnboarding() {
        showOnboarding();
        onboarding.checkSaved(false);
    }

    private void showOnboarding() {
        if (showingOnboarding) return;
        hideKeyboard();
        showingOnboarding = true;
        if (resumed && assistant != null) assistant.paused();
        getWindow().setStatusBarColor(OrbitOnboardingMotion.BLACK);
        getWindow().setNavigationBarColor(OrbitOnboardingMotion.BLACK);
        onboardingView.begin();
        setRootContent(onboardingView);
    }

    void finishOnboarding() {
        if (onboarding.complete()) openIde(true);
    }

    private void openIde(boolean animate) {
        hideKeyboard();
        onboardingView.stop();
        showingOnboarding = false;
        getWindow().setStatusBarColor(OrbitAssistantViewVisual.BG);
        getWindow().setNavigationBarColor(OrbitAssistantViewVisual.BG);
        if (assistant == null) assistant = new OrbitAssistantController(this);
        assistant.navigate("assistant");
        if (resumed) assistant.resumed();
        bridgeRecovery.checkSoon();
        View panel = activeContentView();
        if (animate && panel != null && ValueAnimator.areAnimatorsEnabled()) {
            float offset = 30 * getResources().getDisplayMetrics().density;
            panel.animate().cancel();
            panel.setAlpha(0f);
            panel.setScaleX(.96f);
            panel.setScaleY(.96f);
            panel.setTranslationY(offset);
            panel.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0).setDuration(480)
                    .setInterpolator(OrbitAssistantViewVisual.SPRING_SNAPPY).start();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (showingOnboarding) onboarding.refresh();
        else if (assistant != null) assistant.resumed();
        bridgeRecovery.resume();
    }

    @Override
    protected void onPause() {
        bridgeRecovery.pause();
        if (!showingOnboarding && assistant != null) assistant.paused();
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        bridgeRecovery.destroy();
        if (assistant != null) assistant.destroyed();
        if (splashOverlay != null) {
            splashOverlay.cancel();
            splashOverlay = null;
        }
        if (onboardingView != null) onboardingView.stop();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == OrbitActivityRequests.TERMUX_PERMISSION) {
            bridgeRecovery.permissionResult(results.length > 0
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
    }

    void pickOnboardingPairing() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/json")
                .addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(picker, OrbitActivityRequests.ONBOARDING_PAIR_DOCUMENT);
        } catch (ActivityNotFoundException error) {
            toast(localized(R.string.file_selector_unavailable_paste_the_link_or));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == OrbitActivityRequests.ONBOARDING_PAIR_DOCUMENT) {
            if (showingOnboarding && resultCode == RESULT_OK && data != null && data.getData() != null) {
                new Thread(() -> readPairingDocument(data), "orbita-pairing-import").start();
            }
            return;
        }
        if (assistant != null && assistant.onActivityResult(requestCode, resultCode, data)) return;
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void readPairingDocument(Intent data) {
        try (InputStream input = getContentResolver().openInputStream(data.getData())) {
            if (input == null) throw new IOException();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int size; (size = input.read(buffer)) != -1;) {
                if (output.size() + size > 16 * 1024) throw new IOException();
                output.write(buffer, 0, size);
            }
            String json = new String(output.toByteArray(), StandardCharsets.UTF_8).trim();
            if (!json.startsWith("{")) throw new IOException();
            ui.post(() -> {
                if (showingOnboarding && !isDestroyed()) onboardingView.submitPairing(json);
            });
        } catch (IOException | SecurityException error) {
            ui.post(() -> {
                if (!showingOnboarding || isDestroyed()) return;
                onboardingView.receivingLink();
                onboarding.fileError();
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (showingOnboarding) {
            if (!onboardingView.back()) super.onBackPressed();
            return;
        }
        PanelEntry top = stack.peek();
        if (top != null && assistant != null && assistant.back(top.scene)) return;
        if (stack.size() > 1) {
            stack.pop();
            renderTop(-1);
            return;
        }
        super.onBackPressed();
    }

    void showPanel(String scene, View panel) {
        if (panel == null) return;
        if (panel.getParent() instanceof ViewGroup) {
            ((ViewGroup) panel.getParent()).removeView(panel);
        }
        if ("assistant".equals(scene)) {
            stack.clear();
            stack.push(new PanelEntry(scene, panel));
        } else {
            PanelEntry top = stack.peek();
            if (top != null && scene.equals(top.scene)) {
                stack.pop();
            }
            stack.push(new PanelEntry(scene, panel));
        }
        renderTop(1);
    }

    void goHome() {
        hideKeyboard();
        boolean popped = stack.size() > 1;
        while (stack.size() > 1) {
            stack.pop();
        }
        if (stack.isEmpty() && assistant != null) {
            assistant.navigate("assistant");
            return;
        }
        renderTop(popped ? -1 : 0);
    }

    private void renderTop(int direction) {
        if (showingOnboarding) return;
        PanelEntry top = stack.peek();
        View current = activeContentView();
        if (top == null) {
            setRootContent(null);
            return;
        }
        boolean changed = current != top.view;
        setRootContent(top.view);
        if (changed && direction != 0 && splashOverlay == null && ValueAnimator.areAnimatorsEnabled()) {
            float shift = direction * 22f * getResources().getDisplayMetrics().density;
            top.view.animate().cancel();
            top.view.setAlpha(0f);
            top.view.setTranslationX(shift);
            top.view.setScaleX(direction > 0 ? 0.978f : 1.015f);
            top.view.setScaleY(direction > 0 ? 0.978f : 1.015f);
            top.view.animate()
                    .alpha(1f).translationX(0f).scaleX(1f).scaleY(1f)
                    .setDuration(300L)
                    .setInterpolator(OrbitAssistantViewVisual.EASE_OUT_EXPO)
                    .start();
        }
    }

    void bridgeStatusChanged() { if (assistant != null) assistant.bridgeStatusChanged(); }

    boolean bridgeReconnecting() {
        return bridgeRecovery != null && bridgeRecovery.reconnecting();
    }

    void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus == null) focus = root;
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null && focus != null) {
            imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
    }

    void toast(String message) {
        if (message == null || message.trim().isEmpty() || isDestroyed()) return;
        ui.post(() -> {
            if (isDestroyed()) return;
            if (activeToast != null) activeToast.cancel();
            activeToast = Toast.makeText(this, message, Toast.LENGTH_SHORT);
            activeToast.show();
        });
    }
}
