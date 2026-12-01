package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.animation.ValueAnimator;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Locale;
import java.util.function.Consumer;

/** Device-code login shared by onboarding and Settings. */
final class OrbitCodexLogin {
    private final OrbitAssistantViewVisual ui;
    private final OrbitModelPicker.Requester request;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private OrbitAssistantSheet sheet;
    private String attempt = "";
    private int generation;

    OrbitCodexLogin(OrbitAssistantViewVisual ui, OrbitModelPicker.Requester request) {
        this.ui = ui;
        this.request = request;
    }

    void cancel() {
        if (sheet != null) sheet.dismiss();
    }

    void start(Consumer<String> connected) {
        if (sheet != null && sheet.isShowing()) return;
        int current = ++generation;
        LinearLayout panel = ui.column();
        ui.padding(panel, 8, 6);
        OrbitMark mark = new OrbitMark();
        LinearLayout.LayoutParams center = new LinearLayout.LayoutParams(ui.dp(80), ui.dp(80));
        center.gravity = Gravity.CENTER_HORIZONTAL;
        panel.addView(mark, center);
        TextView status = ui.text(localized(R.string.codex_requesting), 13, TEXT);
        status.setGravity(Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(panel, status, MATCH, WRAP);
        LinearLayout codePanel = ui.boxed(14);
        ui.gap(panel, 14);
        ui.add(panel, codePanel, MATCH, WRAP);
        codePanel.setVisibility(View.GONE);
        TextView code = ui.title("", 27);
        code.setTypeface(android.graphics.Typeface.MONOSPACE);
        code.setLetterSpacing(.12f);
        code.setGravity(Gravity.CENTER);
        ui.add(codePanel, code, MATCH, 56);
        TextView expires = ui.text("", 11, MUTED);
        expires.setGravity(Gravity.CENTER);
        ui.add(codePanel, expires, MATCH, WRAP);
        ui.gap(codePanel, 8);
        LinearLayout controls = ui.row();
        controls.setGravity(Gravity.CENTER);
        ui.add(codePanel, controls, MATCH, WRAP);
        TextView retry = ui.pill(localized(R.string.try_again), "sync", true, () -> {
            cancel();
            new Handler(Looper.getMainLooper()).post(() -> start(connected));
        });
        retry.setGravity(Gravity.CENTER);
        retry.setVisibility(View.GONE);
        ui.add(panel, retry, MATCH, 42);
        Consumer<String> fail = message -> {
            if (current != generation) return;
            status.setText(message);
            codePanel.setVisibility(View.GONE);
            retry.setVisibility(View.VISIBLE);
            mark.stop();
        };
        sheet = new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.codex_sign_in))
                .setView(panel).setNegativeButton(localized(R.string.close), null).show();
        sheet.setOnDismissListener(dialog -> {
            ++generation;
            handler.removeCallbacksAndMessages(null);
            mark.stop();
            cancelAttempt(attempt);
            attempt = "";
            sheet = null;
        });
        mark.start();
        request.request("codex.login.start", new JSONObject(), value -> {
            String remote = value.optString("attempt");
            if (current != generation) {
                cancelAttempt(remote);
                return;
            }
            attempt = remote;
            Uri uri = Uri.parse(value.optString("verification_url"));
            String userCode = value.optString("user_code");
            if (!"https://auth.openai.com/codex/device".equals(uri.toString()) || remote.isEmpty() || userCode.isEmpty()) {
                fail.accept(localized(R.string.the_login_address_you_received_is_invalid));
                return;
            }
            status.setText(localized(R.string.codex_authorize));
            code.setText(userCode);
            codePanel.setVisibility(View.VISIBLE);
            if (ValueAnimator.areAnimatorsEnabled()) {
                codePanel.setAlpha(0);
                codePanel.setTranslationY(ui.dp(10));
                codePanel.animate().alpha(1).translationY(0).setDuration(300).setInterpolator(SPRING).start();
            }
            Runnable copyCode = () -> {
                ClipboardManager clipboard = (ClipboardManager) ui.activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                ClipData clip = ClipData.newPlainText("Codex", userCode.replace("-", "").trim());
                android.os.PersistableBundle extras = new android.os.PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                clip.getDescription().setExtras(extras);
                clipboard.setPrimaryClip(clip);
            };
            ui.add(controls, ui.pill(localized(R.string.codex_copy_code), "copy", false, copyCode), WRAP, 40);
            ui.gap(controls, 8);
            ui.add(controls, ui.pill(localized(R.string.codex_browser), "link", true, () -> {
                try {
                    copyCode.run();
                    ui.activity.startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
                } catch (ActivityNotFoundException | SecurityException error) {
                    status.setText(localized(R.string.no_browser_available_to_open_authorization));
                }
            }), WRAP, 40);
            poll(current, remote, value.optLong("expires_at"), status, expires, codePanel, mark, fail, connected);
        }, fail);
    }

    private void poll(int current, String remote, long deadline, TextView status, TextView expires,
                      View codePanel, OrbitMark mark, Consumer<String> fail, Consumer<String> connected) {
        long remaining = Math.max(0, deadline - System.currentTimeMillis() / 1000);
        expires.setText(String.format(Locale.ROOT, "%02d:%02d", remaining / 60, remaining % 60));
        if (remaining <= 0) {
            fail.accept(localized(R.string.codex_expired));
            return;
        }
        handler.postDelayed(() -> {
            if (current != generation) return;
            request.request("codex.login.poll", OrbitAssistantBridge.object("attempt", remote), value -> {
                if (current != generation) return;
                switch (value.optString("status")) {
                    case "completed":
                        attempt = "";
                        codePanel.setVisibility(View.GONE);
                        mark.complete();
                        status.setText(localized(R.string.codex_connected));
                        String account = value.optString("account_id");
                        handler.postDelayed(() -> {
                            if (current != generation) return;
                            cancel();
                            connected.accept(account);
                        }, 480);
                        break;
                    case "failed":
                    case "cancelled":
                        fail.accept(value.optString("error", localized(R.string.codex_expired)));
                        break;
                    default:
                        status.setText(localized(R.string.codex_authorize));
                        poll(current, remote, deadline, status, expires, codePanel, mark, fail, connected);
                }
            }, error -> {
                if (current != generation) return;
                status.setText(error);
                poll(current, remote, deadline, status, expires, codePanel, mark, fail, connected);
            });
        }, 1500);
    }

    private void cancelAttempt(String id) {
        if (!id.isEmpty()) request.request("codex.login.cancel", OrbitAssistantBridge.object("attempt", id),
                ignored -> {}, ignored -> {});
    }

    private final class OrbitMark extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private ValueAnimator motion;
        private float angle;
        private boolean done;

        OrbitMark() { super(ui.activity); }

        void start() {
            if (!ValueAnimator.areAnimatorsEnabled()) return;
            motion = ValueAnimator.ofFloat(0, 360);
            motion.setDuration(2200);
            motion.setInterpolator(new LinearInterpolator());
            motion.setRepeatCount(ValueAnimator.INFINITE);
            motion.addUpdateListener(value -> { angle = (float) value.getAnimatedValue(); invalidate(); });
            motion.start();
        }

        void stop() {
            if (motion != null) motion.cancel();
        }

        void complete() { stop(); done = true; invalidate(); }

        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(cx, cy) * .74f;
            bounds.set(cx - r, cy - r, cx + r, cy + r);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(ui.dp(2));
            paint.setColor(BORDER);
            canvas.drawOval(bounds, paint);
            paint.setColor(done ? GREEN : ACCENT);
            canvas.drawArc(bounds, angle - 90, done ? 360 : 104, false, paint);
            if (done) {
                canvas.drawLine(cx - r * .30f, cy, cx - r * .08f, cy + r * .22f, paint);
                canvas.drawLine(cx - r * .08f, cy + r * .22f, cx + r * .35f, cy - r * .24f, paint);
            } else {
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, ui.dp(4), paint);
            }
        }
    }
}
