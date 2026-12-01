package com.orbita.ide;

import static com.orbita.ide.OrbitStrings.localized;

import android.animation.ValueAnimator;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.Consumer;

import static com.orbita.ide.OrbitAssistantViewVisual.MATCH;
import static com.orbita.ide.OrbitAssistantViewVisual.WRAP;
import static com.orbita.ide.OrbitOnboardingMotion.BLACK;
import static com.orbita.ide.OrbitOnboardingMotion.EASE;
import static com.orbita.ide.OrbitOnboardingMotion.MINT;

final class OrbitOnboardingView extends FrameLayout {
    private static final String INSTALL_SCRIPT_URL =
            "https://raw.githubusercontent.com/andr3y-real/orbita-ide/v1.0.14/install.sh";
    private static final String INSTALL_COMMAND = "curl -fsSL " + INSTALL_SCRIPT_URL + " | bash -s -- --allow-app";
    private static final int WHITE = 0xfffafafa;
    private static final int MUTED = 0xffadadad;
    private static final int BORDER = 0xff303030;
    private static final int GREEN_BORDER = 0xff186241;
    private static final int CARD = 0xd5111111;
    private static final int ERROR = 0xfff6a697;

    private enum Step {
        PREPARATION(0), TERMUX(1), PROVIDERS(2), ANTIGRAVITY(2), READY(3);
        final int index;
        Step(int index) { this.index = index; }
    }

    private final MainActivity activity;
    private final OrbitOnboarding onboarding;
    private final OrbitAssistantBridge bridge;
    private final OrbitAssistantViewVisual ui;
    private final OrbitGoogleLogin login;
    private final OrbitCodexLogin codexLogin;
    private final OrbitOnboardingMotion.Horizon horizon;
    private final LinearLayout strip;
    private final FrameLayout stage;
    private Step step;
    private OrbitOnboarding.State state = OrbitOnboarding.State.CHECKING;
    private boolean termuxInstalled;
    private String message = "";
    private JSONObject catalog;
    private String catalogError = "";
    private int catalogRequest;
    private ScrollView page;
    private TextView termuxBadge;
    private TextView termuxStatus;
    private TextView termuxDetail;
    private ProgressBar termuxProgress;
    private View copyAction;
    private View termuxAction;
    private LinearLayout providerList;
    private TextView oauthStatus;
    private View oauthButton;

    OrbitOnboardingView(MainActivity activity, OrbitOnboarding onboarding) {
        super(activity);
        this.activity = activity;
        this.onboarding = onboarding;
        bridge = OrbitAssistantBridge.get(activity);
        ui = new OrbitAssistantViewVisual(activity);
        login = new OrbitGoogleLogin(activity, this::request, bridge::port);
        codexLogin = new OrbitCodexLogin(ui, this::request);
        setBackgroundColor(BLACK);

        horizon = new OrbitOnboardingMotion.Horizon(activity);
        addView(horizon, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout shell = ui.column();
        FrameLayout.LayoutParams shellLayout = new FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER);
        addView(shell, shellLayout);
        shell.addOnLayoutChangeListener((view, l, t, r, b, pl, pt, pr, pb) -> {
            int width = Math.min(getWidth(), ui.dp(540));
            if (width > 0 && view.getLayoutParams().width != width) {
                view.getLayoutParams().width = width;
                view.requestLayout();
            }
        });

        LinearLayout header = ui.row();
        header.setPadding(ui.dp(16), 0, ui.dp(12), 0);
        TextView wordmark = ui.text("Órbita", 26, WHITE);
        wordmark.setLetterSpacing(-.04f);
        ui.flex(header, wordmark);
        ImageView more = ui.icon("dots_h", 20, WHITE);
        more.setContentDescription(localized(R.string.onboarding_options));
        ui.clickable(more, Color.TRANSPARENT, 20, 0, () -> menu(more));
        ui.add(header, more, 42, 42);
        ui.add(shell, header, MATCH, 54);

        strip = ui.row();
        strip.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        ui.add(shell, strip, MATCH, 40);
        stage = new FrameLayout(activity);
        stage.setClipChildren(false);
        ui.flex(shell, stage);
    }

    void begin() {
        stop();
        state = OrbitOnboarding.State.CHECKING;
        message = "";
        catalog = null;
        catalogError = "";
        changeStep(Step.PREPARATION, false);
    }

    void receivingLink() {
        if (step != Step.TERMUX) changeStep(Step.TERMUX, true);
    }

    void stop() {
        login.cancel();
        codexLogin.cancel();
        ++catalogRequest;
    }

    void render(OrbitOnboarding.State next, boolean installed, String detail) {
        boolean justPaired = state != OrbitOnboarding.State.PAIRED && next == OrbitOnboarding.State.PAIRED;
        state = next;
        termuxInstalled = installed;
        message = detail;
        if (justPaired) {
            changeStep(Step.PROVIDERS, true);
            refreshCatalog();
            return;
        }
        renderTermuxDetection();
        if (step == Step.TERMUX) renderTermuxStatus();
    }

    boolean back() {
        if (step == Step.TERMUX) {
            if (isChecking()) return true;
            changeStep(Step.PREPARATION, true);
        } else if (step == Step.ANTIGRAVITY) {
            changeStep(Step.PROVIDERS, true);
            refreshCatalog();
        } else if (step == Step.READY) {
            changeStep(Step.PROVIDERS, true);
        } else {
            return false;
        }
        return true;
    }

    void openManualPairing() {
        EditText input = ui.field(localized(R.string.paste_the_link_orbita_pair_or_json), "", true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setMinLines(2);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        new OrbitAssistantSheet.Builder(ui).setOnboardingStyle(true)
                .setTitle(localized(R.string.manual_pairing))
                .setMessage(localized(R.string.paste_the_link_or_the_json_that))
                .setView(input)
                .setNeutralButton(localized(R.string.ui_import_json), (dialog, which) -> activity.pickOnboardingPairing())
                .setPositiveButton(localized(R.string.connect), (dialog, which) -> submitPairing(input.getText().toString()))
                .show();
    }

    void submitPairing(String value) {
        receivingLink();
        onboarding.testConnection(value);
    }

    private void menu(View anchor) {
        PopupMenu popup = new PopupMenu(activity, anchor);
        popup.getMenu().add(0, 1, 0, localized(R.string.manual_pairing)).setEnabled(!isChecking());
        popup.getMenu().add(0, 2, 1, localized(R.string.clear_pairing));
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: openManualPairing(); return true;
                case 2:
                    ui.confirm(localized(R.string.clear_pairing_2), localized(R.string.orbita_will_ask_to_connect_with_termux),
                            localized(R.string.clear), () -> {
                                begin();
                                onboarding.reset();
                            });
                    return true;
                default: return false;
            }
        });
        popup.show();
    }

    private void changeStep(Step next, boolean animate) {
        if (step == Step.ANTIGRAVITY && next != Step.ANTIGRAVITY) login.cancel();
        boolean forward = step == null || next.index >= step.index;
        step = next;
        renderStrip();
        termuxBadge = null;
        termuxStatus = null;
        termuxDetail = null;
        termuxProgress = null;
        providerList = null;
        oauthStatus = null;

        ScrollView outgoing = page;
        ScrollView incoming = ui.scroll();
        page = incoming;
        incoming.setFillViewport(true);
        incoming.setVerticalScrollBarEnabled(false);
        incoming.setClipToPadding(false);
        LinearLayout content = ui.column();
        content.setPadding(ui.dp(16), ui.dp(26), ui.dp(16), ui.dp(28));
        incoming.addView(content, new ScrollView.LayoutParams(MATCH, WRAP));
        switch (next) {
            case PREPARATION: preparation(content); break;
            case TERMUX: termux(content); break;
            case PROVIDERS: providers(content); break;
            case ANTIGRAVITY: antigravity(content); break;
            case READY: ready(content); break;
        }
        for (int i = stage.getChildCount() - 1; i >= 0; i--) {
            View previous = stage.getChildAt(i);
            previous.animate().cancel();
            if (previous != outgoing) stage.removeViewAt(i);
        }
        stage.addView(incoming, new FrameLayout.LayoutParams(MATCH, MATCH));
        if (animate && ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow()) {
            if (outgoing != null) {
                outgoing.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                outgoing.animate().alpha(0).translationX(ui.dp(forward ? -16 : 16)).setDuration(175)
                        .setInterpolator(EASE).withEndAction(() -> stage.removeView(outgoing)).start();
            }
            incoming.setAlpha(0f);
            incoming.setTranslationX(ui.dp(forward ? 18 : -18));
            incoming.setTranslationY(ui.dp(10));
            incoming.animate().alpha(1f).translationX(0).translationY(0).setDuration(370)
                    .setInterpolator(EASE).start();
            horizon.lightSweep();
            enterContent(content);
        } else if (outgoing != null) {
            stage.removeView(outgoing);
        }
        sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        horizon.lightSweep();
        if (page != null && ValueAnimator.areAnimatorsEnabled()) enterContent((LinearLayout) page.getChildAt(0));
    }

    private void enterContent(LinearLayout content) {
        int count = 0;
        for (int i = 0; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            if (!(child instanceof LinearLayout)) continue;
            child.animate().cancel();
            child.setAlpha(0f);
            child.setTranslationY(ui.dp(12));
            child.animate().alpha(1).translationY(0).setStartDelay(Math.min(160, count++ * 48))
                    .setDuration(420).setInterpolator(EASE).start();
        }
    }

    private void renderStrip() {
        strip.removeAllViews();
        String[] labels = {localized(R.string.preparation), "Termux", localized(R.string.providers), localized(R.string.ready)};
        float[] weights = {1.12f, .86f, 1.10f, .76f};
        for (int index = 0; index < labels.length; index++) {
            if (index != 0) {
                View connector = new View(activity);
                connector.setBackgroundColor(index <= step.index ? 0xff373737 : 0xff232323);
                ui.add(strip, connector, 5, 1);
            }
            boolean active = index == step.index;
            boolean done = index < step.index;
            boolean linked = index == 1 && done;
            int ink = active ? BLACK : WHITE;
            LinearLayout chip = ui.row();
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(ui.dp(3), 0, ui.dp(3), 0);
            chip.setBackground(ui.background(active ? WHITE : 0xff121212, 20,
                    active ? 0 : linked ? 0xff278857 : 0xff252525));
            if (done) {
                ui.add(chip, ui.icon("check", 11, linked ? MINT : WHITE), 15, 17);
            } else {
                TextView number = ui.title(Integer.toString(index + 1), 11);
                number.setTextColor(ink);
                number.setGravity(Gravity.CENTER);
                if (!active) number.setBackground(ui.background(0xff262626, 10, 0));
                ui.add(chip, number, 17, 17);
            }
            ui.gap(chip, 3);
            TextView label = active ? ui.title(labels[index], 10) : ui.text(labels[index], 10, ink);
            label.setTextColor(ink);
            label.setSingleLine();
            label.setAutoSizeTextTypeUniformWithConfiguration(7, 10, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            ui.add(chip, label, WRAP, MATCH);
            strip.addView(chip, new LinearLayout.LayoutParams(0, ui.dp(26), weights[index]));
        }
    }

    private void preparation(LinearLayout content) {
        hero(content, "ai", localized(R.string.set_up_orbita),
                localized(R.string.let_s_configure_the_ide_on_your), false, false);
        LinearLayout setup = card(content, localized(R.string.what_will_be_configured), false);
        info(setup, "terminal", "Termux", localized(R.string.ui_local_linux_environment_where_the_agent_runs), null);
        info(setup, "layers", localized(R.string.ui_python_bridge), localized(R.string.connects_the_ide_to_the_agents_git), null);
        info(setup, "link", localized(R.string.local_pairing), localized(R.string.automatic_and_secure_connection_between_the_app), null);
        ui.gap(content, 16);
        LinearLayout requirements = card(content, localized(R.string.ui_requirements), false);
        info(requirements, "device", localized(R.string.android_8_0_or_higher), null, null);
        termuxBadge = badge("");
        info(requirements, "terminal", localized(R.string.ui_termux_installed), null, termuxBadge);
        info(requirements, "wifi", localized(R.string.internet_connection),
                localized(R.string.to_download_dependencies_and_connect_providers), null);
        renderTermuxDetection();
        LinearLayout footer = footer(content);
        action(footer, localized(R.string.continue_action), null, "arrow_right", true, () -> changeStep(Step.TERMUX, true));
        action(footer, localized(R.string.i_already_have_the_bridge_configured), null, null, false, () -> {
            changeStep(Step.TERMUX, true);
            openManualPairing();
        });
    }

    private void termux(LinearLayout content) {
        hero(content, "ai", localized(R.string.ui_install_the_bridge_in_termux),
                localized(R.string.ui_paste_the_command_below_into_termux_it), false, false);
        LinearLayout command = card(content, localized(R.string.installation_command), false);
        ui.gap(command, 10);
        TextView code = ui.text(INSTALL_COMMAND, 12, 0xffa5edbd);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(true);
        code.setLineSpacing(ui.dp(3), 1f);
        code.setBackground(ui.background(0xff0c0c0c, 11, 0xff292929));
        ui.padding(code, 11, 11);
        ui.add(command, code, MATCH, WRAP);
        ui.gap(command, 9);
        copyAction = action(command, localized(R.string.copy_command), "copy", null, true, this::copyCommand);
        ui.gap(command, 9);
        ui.add(command, paragraph(localized(R.string.the_command_enables_bridge_recovery_on_termux)
                + localized(R.string.android_asks_for_permission_from_orbita_when)), MATCH, WRAP);
        ui.gap(content, 16);

        LinearLayout waiting = card(content, null, false);
        LinearLayout line = ui.row();
        termuxProgress = new ProgressBar(activity, null, android.R.attr.progressBarStyleSmall);
        termuxProgress.setIndeterminateTintList(ColorStateList.valueOf(WHITE));
        ui.add(line, termuxProgress, 22, 22);
        ui.gap(line, 10);
        termuxStatus = ui.title("", 15);
        termuxStatus.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.flex(line, termuxStatus);
        ui.add(waiting, line, MATCH, WRAP);
        ui.gap(waiting, 9);
        termuxDetail = paragraph("");
        ui.add(waiting, termuxDetail, MATCH, WRAP);
        divider(waiting);
        TextView importLink = ui.text(localized(R.string.or_import_json_file_manually), 13, WHITE);
        importLink.setPaintFlags(importLink.getPaintFlags() | android.graphics.Paint.UNDERLINE_TEXT_FLAG);
        importLink.setMinHeight(ui.dp(40));
        ui.clickable(importLink, Color.TRANSPARENT, 8, 0, activity::pickOnboardingPairing);
        ui.add(waiting, importLink, MATCH, WRAP);
        TextView pasteLink = ui.text(localized(R.string.paste_link_or_pairing_json), 12, MUTED);
        pasteLink.setMinHeight(ui.dp(35));
        ui.clickable(pasteLink, Color.TRANSPARENT, 8, 0, this::openManualPairing);
        ui.add(waiting, pasteLink, MATCH, WRAP);

        LinearLayout footer = footer(content);
        termuxAction = action(footer, localized(R.string.open_termux), "terminal", "arrow_right", true, this::openTermux);
        action(footer, localized(R.string.back), "arrow_left", null, false, this::back);
        renderTermuxStatus();
    }

    private void providers(LinearLayout content) {
        hero(content, "check", localized(R.string.pairing_complete),
                localized(R.string.orbita_is_connected_to_the_bridge_on), true, true);
        LinearLayout connection = card(content, localized(R.string.connection_status), true);
        TextView active = badge(localized(R.string.active_3));
        styleBadge(active, true);
        info(connection, "layers", localized(R.string.ui_python_bridge), "Online (localhost:" + bridge.port() + ")", active);
        divider(connection);
        info(connection, "link", localized(R.string.pairing_token), localized(R.string.authentication_confirmed), ui.icon("check", 18, MINT));
        divider(connection);
        info(connection, "terminal", "Terminal PTY & Git", localized(R.string.available_on_the_bridge), ui.icon("check", 18, MINT));

        providerList = ui.column();
        ui.add(content, providerList, MATCH, WRAP);
        renderCatalog(false);
        LinearLayout footer = footer(content);
        action(footer, localized(R.string.configure_providers), null, "arrow_right", true, () -> editProvider(null));
        action(footer, localized(R.string.codex_sign_in), "ai", null, false,
                () -> codexLogin.start(this::codexConnected));
        action(footer, localized(R.string.set_up_account_antigravity), "wand", null, false,
                () -> changeStep(Step.ANTIGRAVITY, true));
        action(footer, localized(R.string.go_straight_to_the_ide), null, null, false, activity::finishOnboarding);
    }

    private void antigravity(LinearLayout content) {
        hero(content, "wand", localized(R.string.account_antigravity),
                localized(R.string.sign_in_with_your_google_account_to), true, false);
        LinearLayout account = card(content, localized(R.string.sign_in_with_google), false);
        info(account, "device", localized(R.string.authorization_in_the_browser),
                localized(R.string.confirm_your_google_account_and_then_return), null);
        divider(account);
        oauthStatus = paragraph(localized(R.string.checking_bridge_configuration));
        oauthStatus.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(account, oauthStatus, MATCH, WRAP);
        JSONArray accounts = googleAccounts();
        for (int i = 0; accounts != null && i < accounts.length(); i++) {
            JSONObject existing = accounts.optJSONObject(i);
            if (existing != null) info(account, "check", existing.optString("email", localized(R.string.google_account)),
                    localized(R.string.connected_account), null);
        }
        LinearLayout footer = footer(content);
        oauthButton = action(footer, accounts != null && accounts.length() > 0
                        ? localized(R.string.connect_another_google_account) : localized(R.string.sign_in_with_google),
                null, "arrow_right", true, this::startLogin);
        oauthButton.setEnabled(false);
        refreshGoogleStatus();
        if (accounts != null && accounts.length() > 0) {
            action(footer, localized(R.string.use_connected_account), null, null, false, this::goReady);
        }
        action(footer, localized(R.string.back), "arrow_left", null, false, this::back);
    }

    private void ready(LinearLayout content) {
        hero(content, "check", localized(R.string.all_ready),
                localized(R.string.your_orbita_is_now_configured_now_just), true, true);
        LinearLayout setup = card(content, localized(R.string.setup_complete), true);
        info(setup, "link", localized(R.string.bridge_connected), "Termux · localhost:" + bridge.port(),
                ui.icon("check", 18, MINT));
        providerList = ui.column();
        ui.add(content, providerList, MATCH, WRAP);
        renderCatalog(true);
        LinearLayout footer = footer(content);
        action(footer, localized(R.string.login_to_ide), null, "arrow_right", true, activity::finishOnboarding);
        action(footer, localized(R.string.choose_models), "sliders", null, false, this::chooseModels);
        action(footer, localized(R.string.back_to_providers), "arrow_left", null, false, this::back);
    }

    private void goReady() {
        changeStep(Step.READY, true);
        refreshCatalog();
    }

    private void refreshCatalog() {
        int current = ++catalogRequest;
        request("providers.list", OrbitAssistantBridge.object(), value -> {
            if (current != catalogRequest) return;
            catalog = value;
            catalogError = "";
            renderCatalog(step == Step.READY);
        }, error -> {
            if (current != catalogRequest) return;
            catalogError = error;
            renderCatalog(step == Step.READY);
        });
    }

    private JSONArray googleAccounts() {
        JSONObject google = catalog == null ? null : catalog.optJSONObject("google");
        return google == null ? null : google.optJSONArray("accounts");
    }

    private void renderCatalog(boolean ready) {
        if (providerList == null) return;
        providerList.removeAllViews();
        JSONArray accounts = googleAccounts();
        JSONArray providers = catalog == null ? null : catalog.optJSONArray("providers");
        boolean hasProviders = (accounts != null && accounts.length() > 0)
                || (providers != null && providers.length() > 0);
        if (!hasProviders && catalogError.isEmpty() && !ready) return;

        ui.gap(providerList, 16);
        LinearLayout group = card(providerList, localized(R.string.configured_providers), false);
        if (!catalogError.isEmpty()) {
            ui.add(group, paragraph(catalogError), MATCH, WRAP);
            action(group, localized(R.string.update_list), "sync", null, false, this::refreshCatalog);
        } else if (catalog == null) {
            ui.add(group, paragraph(localized(R.string.loading_providers)), MATCH, WRAP);
        } else if (!hasProviders) {
            ui.add(group, paragraph(localized(R.string.no_providers_configured)), MATCH, WRAP);
        }
        for (int i = 0; accounts != null && i < accounts.length(); i++) {
            JSONObject account = accounts.optJSONObject(i);
            if (account == null) continue;
            LinearLayout row = info(group, "wand", "Antigravity", account.optString("email", localized(R.string.google_account)),
                    ui.icon("check", 18, MINT));
            ui.clickable(row, Color.TRANSPARENT, 10, 0, () -> changeStep(Step.ANTIGRAVITY, true));
        }
        for (int i = 0; providers != null && i < providers.length(); i++) {
            JSONObject provider = providers.optJSONObject(i);
            if (provider == null) continue;
            int count = provider.optInt("model_count");
            String detail = count > 0 ? count + (count == 1 ? localized(R.string.model_available) : localized(R.string.available_models))
                    : localized(R.string.saved_models_not_yet_loaded);
            LinearLayout row = info(group, "layers", provider.optString("name", localized(R.string.provider)), detail,
                    ui.icon("chevron", 15, MUTED));
            if ("codex".equals(provider.optString("kind"))) {
                ui.clickable(row, Color.TRANSPARENT, 10, 0, this::chooseModels);
            } else {
                ui.clickable(row, Color.TRANSPARENT, 10, 0, () -> editProvider(provider));
            }
        }
        if (hasProviders && !ready) {
            action(group, localized(R.string.continue_with_these_providers), null, "arrow_right", false, this::goReady);
        }
    }

    private void editProvider(JSONObject existing) {
        OrbitProviderEditor.showInOnboarding(ui, this::request, existing, saved -> {
            if (isAttachedToWindow() && state == OrbitOnboarding.State.PAIRED) goReady();
        }, id -> refreshCatalog(), activity::toast);
    }

    private void codexConnected(String id) {
        request("providers.fetch_models", OrbitAssistantBridge.object("provider_id", id), value -> goReady(), error -> {
            activity.toast(error);
            goReady();
        });
    }

    private void chooseModels() {
        OrbitModelPicker.show(ui, this::request, "chat", () -> changeStep(Step.ANTIGRAVITY, true),
                (scope, label) -> refreshCatalog(), activity::toast);
    }

    private void refreshGoogleStatus() {
        TextView label = oauthStatus;
        request("google.status", OrbitAssistantBridge.object(), result -> {
            if (oauthStatus != label) return;
            boolean configured = result.optBoolean("configured");
            oauthButton.setEnabled(configured);
            updateOauth(configured ? localized(R.string.login_will_open_in_the_browser)
                    : localized(R.string.google_sign_in_is_not_yet_configured), !configured);
        }, error -> {
            if (oauthStatus != label) return;
            updateOauth(error, true);
            oauthButton.setEnabled(true);
        });
    }

    private void startLogin() {
        oauthButton.setEnabled(false);
        login.start(text -> updateOauth(text, false), accountId -> {
            if (step != Step.ANTIGRAVITY) return;
            if (accountId.isEmpty()) {
                goReady();
                return;
            }
            updateOauth(localized(R.string.account_connected_searching_for_antigravity_models), false);
            request("google.models", OrbitAssistantBridge.object("account_id", accountId), value -> {
                if (step == Step.ANTIGRAVITY) goReady();
            }, error -> {
                if (step != Step.ANTIGRAVITY) return;
                activity.toast(localized(R.string.account_connected) + error);
                goReady();
            });
        }, error -> {
            if (step != Step.ANTIGRAVITY) return;
            updateOauth(error, true);
            oauthButton.setEnabled(true);
        });
    }

    private void updateOauth(String text, boolean error) {
        if (oauthStatus == null) return;
        oauthStatus.setText(text);
        oauthStatus.setTextColor(error ? ERROR : MUTED);
    }

    private void renderTermuxDetection() {
        if (termuxBadge == null) return;
        termuxBadge.setText(termuxInstalled ? "✓  Detectado" : localized(R.string.not_detected));
        styleBadge(termuxBadge, termuxInstalled);
    }

    private boolean isChecking() {
        return state == OrbitOnboarding.State.CHECKING || state == OrbitOnboarding.State.VALIDATING_HANDSHAKE;
    }

    private void renderTermuxStatus() {
        if (termuxStatus == null) return;
        boolean error = state == OrbitOnboarding.State.ERROR || !termuxInstalled;
        if (state == OrbitOnboarding.State.VALIDATING_HANDSHAKE || state == OrbitOnboarding.State.CHECKING) {
            termuxStatus.setText(localized(R.string.validating_the_connection));
            termuxDetail.setText(message);
        } else if (error) {
            termuxStatus.setText(termuxInstalled ? localized(R.string.pairing_failed) : localized(R.string.termux_not_detected));
            termuxDetail.setText(state == OrbitOnboarding.State.ERROR ? message
                    : localized(R.string.install_termux_to_start_bridging_or_import));
        } else {
            termuxStatus.setText(localized(R.string.waiting_for_automatic_pairing));
            termuxDetail.setText(localized(R.string.as_soon_as_the_script_finishes_on));
        }
        termuxStatus.setTextColor(error && !isChecking() ? ERROR : WHITE);
        termuxProgress.setVisibility(error && !isChecking() ? GONE : VISIBLE);
        copyAction.setEnabled(!isChecking());
        termuxAction.setEnabled(!isChecking());
    }

    private void copyCommand() {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText(localized(R.string.ui_orbita_installer), INSTALL_COMMAND));
        onboarding.waiting();
        activity.toast(localized(R.string.ui_command_copied));
    }

    private void openTermux() {
        try {
            Intent launch = activity.getPackageManager().getLaunchIntentForPackage(OrbitOnboarding.TERMUX_PACKAGE);
            if (launch == null) {
                onboarding.termuxUnavailable();
                return;
            }
            activity.startActivity(launch);
            if (!bridge.configured() || state != OrbitOnboarding.State.PAIRED) onboarding.waiting();
        } catch (ActivityNotFoundException | SecurityException error) {
            onboarding.termuxUnavailable();
        }
    }

    private void request(String action, JSONObject payload, Consumer<JSONObject> success, Consumer<String> failure) {
        bridge.request(action, payload, new OrbitAssistantBridge.Reply() {
            @Override public void success(JSONObject value) {
                if (!activity.isDestroyed()) success.accept(value);
            }
            @Override public void failure(String text) {
                if (!activity.isDestroyed()) failure.accept(text);
            }
        });
    }

    private void hero(LinearLayout content, String glyph, String title, String description, boolean centered,
                      boolean success) {
        LinearLayout hero = ui.column();
        hero.setPadding(ui.dp(centered ? 0 : 10), 0, ui.dp(centered ? 0 : 4), 0);
        if (centered) hero.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout mark = new FrameLayout(activity);
        int size = success ? 66 : 47;
        GradientDrawable shape = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                success ? new int[]{0xff0b2a1c, 0xff07110b} : new int[]{0xff161616, 0xff080808});
        shape.setCornerRadius(ui.dp(success ? 16 : 12));
        shape.setStroke(ui.dp(1), success ? 0xff248457 : 0xff444444);
        mark.setBackground(shape);
        if (success) {
            mark.setElevation(ui.dp(8));
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                mark.setOutlineAmbientShadowColor(0xff1dad62);
                mark.setOutlineSpotShadowColor(0xff1dad62);
            }
        }
        View icon = success ? new OrbitOnboardingMotion.Checkmark(activity) : ui.icon(glyph, 30, WHITE);
        mark.addView(icon, new FrameLayout.LayoutParams(ui.dp(success ? 53 : 38), ui.dp(success ? 53 : 38),
                Gravity.CENTER));
        ui.add(hero, mark, size, size);
        ui.gap(hero, 11);
        TextView heading = ui.title(title, 26);
        heading.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        heading.setLetterSpacing(-.027f);
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        if (centered) heading.setGravity(Gravity.CENTER);
        ui.add(hero, heading, MATCH, WRAP);
        ui.gap(hero, 8);
        TextView subtitle = paragraph(description);
        subtitle.setTextSize(14);
        if (centered) subtitle.setGravity(Gravity.CENTER);
        ui.add(hero, subtitle, MATCH, WRAP);
        ui.add(content, hero, MATCH, WRAP);
        ui.gap(content, centered ? 30 : 24);
    }

    private LinearLayout card(LinearLayout parent, String title, boolean green) {
        LinearLayout box = ui.column();
        GradientDrawable surface = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{CARD, 0xe0141414, 0xed0d0d0d});
        surface.setCornerRadius(ui.dp(15));
        surface.setStroke(ui.dp(1), green ? GREEN_BORDER : BORDER);
        box.setBackground(surface);
        ui.padding(box, 13, title == null ? 11 : 13);
        if (title != null) {
            ui.add(box, ui.title(title, 16), MATCH, WRAP);
            ui.gap(box, 5);
        }
        ui.add(parent, box, MATCH, WRAP);
        return box;
    }

    private LinearLayout info(LinearLayout parent, String glyph, String title, String detail,
                              View trailing) {
        LinearLayout row = ui.row();
        row.setPadding(0, ui.dp(6), 0, ui.dp(6));
        row.setMinimumHeight(ui.dp(40));
        ImageView icon = ui.icon(glyph, 21, WHITE);
        icon.setBackground(ui.background(0xff1c1c1c, 9, 0));
        ui.add(row, icon, 34, 34);
        ui.gap(row, 12);
        LinearLayout labels = ui.column();
        labels.setGravity(Gravity.CENTER_VERTICAL);
        ui.add(labels, ui.text(title, 14, WHITE), MATCH, WRAP);
        if (detail != null) {
            ui.gap(labels, 2);
            ui.add(labels, paragraph(detail), MATCH, WRAP);
        }
        ui.flex(row, labels);
        if (trailing != null) {
            ui.gap(row, 7);
            int size = trailing instanceof TextView ? WRAP : 22;
            ui.add(row, trailing, size, size);
        }
        ui.add(parent, row, MATCH, WRAP);
        return row;
    }

    private TextView paragraph(String text) {
        TextView view = ui.text(text, 12, MUTED);
        view.setLineSpacing(ui.dp(3), 1f);
        return view;
    }

    private TextView badge(String text) {
        TextView view = ui.text(text, 10, MINT);
        view.setPadding(ui.dp(7), ui.dp(4), ui.dp(7), ui.dp(4));
        view.setGravity(Gravity.CENTER);
        return view;
    }

    private void styleBadge(TextView view, boolean good) {
        view.setTextColor(good ? 0xffa7ecc4 : ERROR);
        view.setBackground(ui.background(good ? 0xff16251c : 0xff281b19, 8,
                good ? 0xff294636 : 0xff4b2b25));
    }

    private void divider(LinearLayout parent) {
        View line = new View(activity);
        line.setBackgroundColor(0xff303030);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH, ui.dp(1));
        lp.topMargin = ui.dp(4);
        lp.bottomMargin = ui.dp(4);
        parent.addView(line, lp);
    }

    private LinearLayout footer(LinearLayout content) {
        content.addView(new View(activity), new LinearLayout.LayoutParams(1, ui.dp(22), 1));
        LinearLayout footer = ui.column();
        ui.add(content, footer, MATCH, WRAP);
        return footer;
    }

    private View action(LinearLayout parent, String label, String leading, String trailing,
                        boolean primary, Runnable callback) {
        if (parent.getChildCount() != 0) ui.gap(parent, 8);
        LinearLayout body = ui.row();
        body.setGravity(Gravity.CENTER);
        body.setPadding(ui.dp(11), ui.dp(12), ui.dp(11), ui.dp(12));
        body.setMinimumHeight(ui.dp(primary ? 45 : 42));
        int color = primary ? BLACK : WHITE;
        if (leading != null) {
            ui.add(body, ui.icon(leading, 16, color), 19, 19);
            ui.gap(body, 7);
        }
        TextView text = primary ? ui.title(label, 14) : ui.text(label, 13, color);
        text.setTextColor(color);
        text.setGravity(Gravity.CENTER);
        ui.add(body, text, WRAP, WRAP);
        if (trailing != null) {
            ui.gap(body, 8);
            ui.add(body, ui.icon(trailing, 17, color), 19, 19);
        }
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                primary ? new int[]{0xffffffff, 0xfff4f4f4} : new int[]{0x00151515, 0x66101010});
        background.setCornerRadius(ui.dp(15));
        if (!primary) background.setStroke(ui.dp(1), 0xff404040);
        body.setBackground(new RippleDrawable(ColorStateList.valueOf(primary ? 0x26000000 : 0x30ffffff),
                background, ui.background(WHITE, 15, 0)));
        body.setContentDescription(label);
        body.setFocusable(true);
        body.setOnClickListener(view -> callback.run());
        ui.tactile(body);
        ui.add(parent, body, MATCH, WRAP);
        return body;
    }
}
