package com.orbita.ide;

import android.app.Activity;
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

import java.util.ArrayDeque;

public class MainActivity extends Activity {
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
    private final ArrayDeque<PanelEntry> stack = new ArrayDeque<>();
    private Toast activeToast;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root = new FrameLayout(this);
        root.setBackgroundColor(OrbitAssistantViewVisual.BG);
        setContentView(root);
        assistant = new OrbitAssistantController(this);
        assistant.navigate("assistant");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (assistant != null) assistant.resumed();
    }

    @Override
    protected void onPause() {
        if (assistant != null) assistant.paused();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (assistant != null) assistant.destroyed();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (assistant != null && assistant.onActivityResult(requestCode, resultCode, data)) return;
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        PanelEntry top = stack.peek();
        if (top != null && assistant != null && assistant.back(top.scene)) return;
        if (stack.size() > 1) {
            stack.pop();
            renderTop();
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
        renderTop();
    }

    void goHome() {
        hideKeyboard();
        while (stack.size() > 1) {
            stack.pop();
        }
        if (stack.isEmpty() && assistant != null) {
            assistant.navigate("assistant");
            return;
        }
        renderTop();
    }

    private void renderTop() {
        PanelEntry top = stack.peek();
        root.removeAllViews();
        if (top != null) {
            if (top.view.getParent() instanceof ViewGroup) {
                ((ViewGroup) top.view.getParent()).removeView(top.view);
            }
            root.addView(top.view, new FrameLayout.LayoutParams(-1, -1));
        }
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
