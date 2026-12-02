package com.orbita.ide;

import static com.orbita.ide.OrbitAssistantView.array;
import static com.orbita.ide.OrbitAssistantView.json;
import static com.orbita.ide.OrbitAssistantViewVisual.*;
import static com.orbita.ide.OrbitStrings.localized;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.widget.LinearLayout;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.view.Gravity;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.Consumer;

final class OrbitSubagentSheet {
    private static final int[] MEMBER_NAME_COLORS = {0xffb8dfc2, 0xffdac9ee, 0xffefcfad};

    private final OrbitAssistantView owner;
    private final OrbitAssistantViewVisual ui;
    private String job;
    private final String session;
    private final boolean planMode;
    private boolean roomBusy;
    private boolean submitting;
    private String recipientMode = "";
    private String animatedApproval = "";
    private boolean deciding;
    private int decisionRevision;
    private boolean animateRecipients;
    private JSONObject roomState = new JSONObject();
    private String roomError = "";
    private final Runnable nextPoll = this::poll;
    private final Consumer<JSONArray> onUpdate;
    private final Consumer<String> copyResult;
    private final LinearLayout body;
    private final LinearLayout header;
    private final ScrollView scroll;
    private final LinearLayout composer;
    private final EditText reply;
    private final View sendButton;
    private final OrbitAssistantSheet dialog;
    private JSONArray agents;
    private JSONObject team;
    private String selectedId = "";
    private boolean showingMembers;
    private boolean pendingScrollToEnd;
    private JSONObject detail;
    private String detailError = "";
    private String stoppingId = "";
    private int requestVersion;

    OrbitSubagentSheet(OrbitAssistantView owner, String job, JSONArray agents, JSONObject team,
                       Consumer<JSONArray> onUpdate, Consumer<String> copyResult, String session, boolean planMode) {
        this.owner = owner;
        this.ui = owner.ui;
        this.job = job;
        this.agents = agents;
        this.team = team;
        this.onUpdate = onUpdate;
        this.copyResult = copyResult;
        this.session = session;
        this.planMode = planMode;
        LinearLayout panel = ui.column();
        header = ui.row();
        ui.add(panel, header, MATCH, WRAP);
        scroll = ui.scroll();
        body = ui.column();
        ui.padding(body, 0, 10);
        scroll.addView(body);
        ui.flex(panel, scroll);
        composer = ui.row();
        reply = ui.field(localized(R.string.team_reply_hint), "", true);
        reply.setMaxLines(3);
        reply.setMinHeight(ui.dp(40));
        reply.setTextSize(13);
        reply.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NONE);
        ui.flex(composer, reply);
        ui.gap(composer, 5);
        sendButton = ui.iconButton("up", localized(R.string.send), 17,
                () -> submit("route", "", reply.getText().toString()));
        ui.add(composer, sendButton, 40, 42);
        ui.add(panel, ui.line(), MATCH, 1);
        ui.padding(composer, 0, 7);
        ui.add(panel, composer, MATCH, WRAP);
        scroll.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) pendingScrollToEnd = false;
            return false;
        });
        scroll.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            if (pendingScrollToEnd || (reply.hasFocus() && b - t < ob - ot)) scroll.post(this::scrollToEnd);
        });
        body.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
            if (pendingScrollToEnd) scroll.post(this::scrollToEnd);
        });
        String title = team.has("name") ? displayName(team.optString("name")) : localized(R.string.ui_subagents);
        OrbitAssistantSheet.Builder sheet = new OrbitAssistantSheet.Builder(ui).setTitle(title).setFixedView(panel);
        if (team.has("name")) sheet.setFullHeight();
        dialog = sheet.create();
        dialog.setOnDismissListener(unused -> body.removeCallbacks(nextPoll));
        render(team.has("name"), -1);
        dialog.show();
        if (team.has("name")) {
            pendingScrollToEnd = true;
            scroll.post(this::scrollToEnd);
            poll();
        }
    }

    private void scrollToEnd() {
        if (scroll.getHeight() <= 0 || body.getHeight() <= 0) return;
        if (scroll.isLayoutRequested() || body.isLayoutRequested()) {
            scroll.post(this::scrollToEnd);
            return;
        }
        int target = Math.max(0, body.getHeight() - scroll.getHeight());
        scroll.scrollTo(0, target);
        if (scroll.getScrollY() >= target - ui.dp(2)) pendingScrollToEnd = false;
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    void dismiss() {
        dialog.dismiss();
    }

    void watch() {
        roomBusy = true;
        poll();
    }

    private void poll() {
        if (!dialog.isShowing() || deciding) return;
        int revision = decisionRevision;
        owner.request("chat.poll", json("id", job), snapshot -> {
            if (decisionRevision == revision) received(snapshot);
        }, error -> {
            if (!dialog.isShowing() || decisionRevision != revision) return;
            roomError = error;
            render(false, -1);
            body.postDelayed(nextPoll, 1500);
        });
    }

    private void received(JSONObject snapshot) {
        if (!dialog.isShowing()) return;
        String state = snapshot.optString("state");
        boolean wasBusy = roomBusy;
        String previous = roomState.optString("state") + roomState.optString("approval");
        String oldError = roomError;
        if (!roomState.optString("approval").equals(snapshot.optString("approval"))) recipientMode = "";
        roomState = snapshot;
        roomBusy = !(state.equals("completed") || state.equals("cancelled") || state.equals("failed")
                || state.equals("rejected") || state.equals("interrupted") || state.equals("unknown"));
        roomError = state.equals("cancelled") ? localized(R.string.request_interrupted)
                : state.equals("rejected") ? localized(R.string.ui_declined) : snapshot.optString("error");
        JSONObject roster = snapshot.optJSONObject("team");
        if (roster != null) {
            update(job, array(snapshot, "subagents"), roster);
            owner.syncTeamState(job, agents, team);
        }
        if (state.equals("completed") && roster != null && roster.optBoolean("closed")
                && !snapshot.optString("text", "").isEmpty()) owner.refreshAfterTeamClose(session);
        if (roster == null && !roomBusy) {
            agents = new JSONArray();
            if (state.equals("cancelled") || state.equals("interrupted"))
                OrbitAssistantView.put(team, "closed", true);
        }
        if (wasBusy != roomBusy || !previous.equals(state + snapshot.optString("approval")) || !oldError.equals(roomError)) {
            boolean firstPoll = previous.isEmpty() && team.has("name") && !showingMembers && selectedId.isEmpty();
            boolean decisionArrived = "waiting_for_approval".equals(state) && !previous.equals(state + snapshot.optString("approval"));
            render(firstPoll || decisionArrived || body.getHeight() - scroll.getHeight() - scroll.getScrollY() < ui.dp(50), -1);
        }
        body.removeCallbacks(nextPoll);
        if (roomBusy) body.postDelayed(nextPoll, 650);
    }

    void update(String runId, JSONArray latest, JSONObject roster) {
        if (!dialog.isShowing() || !job.equals(runId)) return;
        if (latest.length() == 0 && !roster.has("name")) {
            dismiss();
            return;
        }
        if (agents.toString().equals(latest.toString()) && team.toString().equals(roster.toString())) return;
        JSONObject previous = find(selectedId);
        int previousCount = array(team, "mailbox").length();
        boolean conversation = team.has("name") && !showingMembers && selectedId.isEmpty();
        boolean adjust = conversation && (pendingScrollToEnd || body.getHeight() - scroll.getHeight() - scroll.getScrollY() < ui.dp(50));
        String priorStates = states(agents);
        String priorTeam = team.toString();
        agents = latest;
        team = roster;
        JSONObject selected = find(selectedId);
        if (selected != null) {
            if (previous == null || !previous.toString().equals(selected.toString())) loadDetail(selectedId);
        } else if (!priorStates.equals(states(agents)) || !priorTeam.equals(team.toString()) || !selectedId.isEmpty()) {
            selectedId = "";
            render(adjust, previousCount);
        }
    }

    private String states(JSONArray snapshot) {
        StringBuilder states = new StringBuilder();
        for (int i = 0; i < snapshot.length(); i++) {
            JSONObject item = snapshot.optJSONObject(i);
            if (item != null) states.append(item.optString("id")).append(item.optString("state"));
        }
        return states.toString();
    }

    private JSONObject find(String id) {
        if (id.isEmpty()) return null;
        for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent != null && id.equals(agent.optString("id"))) return agent;
        }
        return null;
    }

    private void navigate(String id, boolean members) {
        selectedId = id;
        showingMembers = members;
        detail = null;
        detailError = "";
        requestVersion++;
        pendingScrollToEnd = false;
        scroll.scrollTo(0, 0);
        render(id.isEmpty() && !members, -1);
        ui.reveal(body, 6, 0);
        if (!id.isEmpty()) loadDetail(id);
    }

    private void loadDetail(String id) {
        int version = ++requestVersion;
        owner.request("chat.subagent.detail", json("id", job, "subagent_id", id), result -> {
            if (!dialog.isShowing() || version != requestVersion || !selectedId.equals(id)) return;
            detail = result;
            detailError = "";
            render(false, -1);
        }, error -> {
            if (!dialog.isShowing() || version != requestVersion || !selectedId.equals(id)) return;
            detailError = error;
            render(false, -1);
        });
    }

    private void render(boolean follow, int priorMessageCount) {
        int offset = scroll.getScrollY();
        body.removeAllViews();
        header.removeAllViews();
        boolean awaitingDecision = "waiting_for_approval".equals(roomState.optString("state"));
        composer.setVisibility(!session.isEmpty() && team.has("name") && !team.optBoolean("closed")
                && !showingMembers && selectedId.isEmpty() ? View.VISIBLE : View.GONE);
        sendButton.setEnabled(!roomBusy && !submitting);
        JSONObject selected = find(selectedId);
        if (selected != null) {
            ui.add(header, ui.iconButton("back", localized(R.string.team_back), 16,
                    () -> navigate("", showingMembers)), 34, 38);
            ui.gap(header, 5);
            ui.flex(header, ui.title(displayName(selected.optString("title")), 15));
            if (isActive(selected) && !stoppingId.equals(selectedId)) {
                ui.add(header, ui.iconButton("stop", localized(R.string.team_interrupt_agent), 15,
                        () -> stop(selectedId)), 40, 38);
            }
            renderDetail(selected);
        } else if (team.has("name") && !showingMembers) {
            int members = array(team, "members").length();
            String status = team.optBoolean("closed") ? localized(R.string.mvp_team_closed)
                    : ui.activity.getString(R.string.team_member_count, members);
            ui.flex(header, ui.text(status, 12, MUTED));
            action(header, localized(R.string.team_members), () -> navigate("", true));
            if (roomBusy && !awaitingDecision) {
                ui.add(header, ui.iconButton("stop", localized(R.string.team_interrupt_agent), 15,
                        () -> owner.request("chat.cancel", json("id", job), this::received)), 40, 40);
            } else if (!roomBusy && !session.isEmpty() && !team.optBoolean("closed")) {
                ui.add(header, ui.iconButton("dots", localized(R.string.team_hub), 16, this::actions), 40, 40);
            }
            renderConversation(priorMessageCount);
            if (roomState.has("approval") && "waiting_for_approval".equals(roomState.optString("state"))) {
                JSONObject approval = roomState.optJSONObject("approval");
                if (approval != null && "team_recipient".equals(approval.optString("type"))) {
                    renderRecipientChoice(approval);
                } else if (approval != null) {
                    renderApproval(approval);
                }
            }
            if ("paused_quota".equals(roomState.optString("state"))) {
                action(body, localized(R.string.resume_execution), () -> owner.request("chat.resume",
                        json("id", job, "pause_id", roomState.optString("pause_id")), this::received));
            }
            String closing = roomState.optString("text", "");
            if (team.optBoolean("closed") && "completed".equals(roomState.optString("state")) && !closing.isEmpty()) {
                bubble("orbita", "", closing, "", null);
            }
            if (!roomError.isEmpty()) {
                TextView statusLine = ui.text(roomError, 12, MUTED);
                ui.padding(statusLine, 4, 8);
                ui.add(body, statusLine, MATCH, WRAP);
            }
        } else {
            if (team.has("name")) {
                ui.flex(header, ui.title(localized(R.string.team_members), 14));
                action(header, localized(R.string.team_conversation), () -> navigate("", false));
            }
            renderMembers();
        }
        pendingScrollToEnd = follow || (pendingScrollToEnd && team.has("name") && !showingMembers && selectedId.isEmpty());
        scroll.post(() -> {
            if (pendingScrollToEnd) scrollToEnd();
            else scroll.scrollTo(0, offset);
        });
    }

    private void renderRecipientChoice(JSONObject approval) {
        LinearLayout card = ui.boxed(12);
        LinearLayout title = ui.row();
        ui.flex(title, ui.title(localized(R.string.team_recipient_prompt), 14));
        ui.add(title, ui.iconButton("close", localized(R.string.cancel), 14,
                () -> decideRecipient(approval, null)), 34, 34);
        ui.add(card, title, MATCH, WRAP);
        TextView excerpt = ui.text(roomState.optString("prompt"), 12, MUTED);
        excerpt.setMaxLines(2);
        excerpt.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.add(card, excerpt, MATCH, WRAP);
        ui.gap(card, 10);
        String intent = approval.optString("intent");
        if ("unclear".equals(intent)) {
            if (recipientMode.isEmpty()) recipientMode = "talk";
            LinearLayout modes = ui.row();
            TextView conversation = ui.pill(localized(R.string.team_route_talk), null, "talk".equals(recipientMode),
                    () -> selectRecipientMode("talk"));
            TextView execution = ui.pill(localized(R.string.team_route_execute), null, "execute".equals(recipientMode),
                    () -> selectRecipientMode("execute"));
            conversation.setMinHeight(ui.dp(34));
            execution.setMinHeight(ui.dp(34));
            ui.flex(modes, conversation);
            ui.gap(modes, 6);
            ui.flex(modes, execution);
            ui.add(card, modes, MATCH, 34);
            ui.gap(card, 7);
            intent = recipientMode;
        }

        LinearLayout recipients = ui.column();
        JSONArray choices = array(approval, "choices");
        for (int i = 0; i < choices.length(); i++) {
            JSONObject choice = choices.optJSONObject(i);
            if (choice == null || !intent.equals(choice.optString("intent"))) continue;
            String member = choice.optString("member");
            LinearLayout action = ui.row();
            ui.padding(action, 8, 5);
            ui.add(action, ui.icon(member.isEmpty() ? "layers" : "ai", 14, memberColor(member)), 22, 22);
            ui.flex(action, member.isEmpty() ? ui.title(localized(R.string.team_route_everyone), 14) : memberName(member, 14));
            ui.add(action, ui.icon("chevron", 13, MUTED), 18, 24);
            ui.materialAction(action, 8, () -> decideRecipient(approval, choice.optString("id")));
            ui.gap(recipients, 4);
            ui.add(recipients, action, MATCH, WRAP);
        }
        ui.add(card, recipients, MATCH, WRAP);
        if (animateRecipients) {
            animateRecipients = false;
            ui.reveal(recipients, 4, 0);
        }
        addApprovalCard(card, approval);
    }

    private void selectRecipientMode(String mode) {
        if (recipientMode.equals(mode)) return;
        recipientMode = mode;
        animateRecipients = true;
        render(true, -1);
    }

    private void decideRecipient(JSONObject approval, String answer) {
        submitDecision(approval, answer != null, answer);
    }

    private void submitDecision(JSONObject approval, boolean allow, String answer) {
        if (deciding || !"waiting_for_approval".equals(roomState.optString("state"))) return;
        JSONObject request = json("id", job, "request_id", approval.optString("request_id"));
        if (answer != null) OrbitAssistantView.put(request, "answer", answer);
        deciding = true;
        decisionRevision++;
        owner.request(allow ? "chat.approve" : "chat.reject", request, snapshot -> {
            deciding = false;
            received(snapshot);
        }, error -> {
            deciding = false;
            owner.toast(error);
            poll();
        });
    }

    private void addApprovalCard(LinearLayout card, JSONObject approval) {
        ui.add(body, card, MATCH, WRAP);
        String id = approval.optString("request_id");
        if (!id.equals(animatedApproval)) {
            animatedApproval = id;
            ui.reveal(card, 7, 0);
        }
    }

    private void renderApproval(JSONObject approval) {
        LinearLayout card = ui.boxed(12);
        String member = approval.optString("subagent");
        boolean editing = approval.optBoolean("team_edit");
        boolean toolAccess = "team_tool_access".equals(approval.optString("type"));
        String question = approval.optString("question");
        if (!member.isEmpty()) ui.add(card, memberName(member, 14), MATCH, WRAP);
        String title = toolAccess ? localized(R.string.team_tools_title)
                : editing ? localized(R.string.team_edit_request)
                : question.isEmpty() ? localized(R.string.team_approval_review) : question;
        ui.add(card, ui.title(title, 14), MATCH, WRAP);
        if (toolAccess) {
            ui.gap(card, 5);
            TextView reason = ui.text(approval.optString("description"), 13, BODY);
            reason.setLineSpacing(ui.dp(2), 1.04f);
            ui.add(card, reason, MATCH, WRAP);
            ui.gap(card, 8);
            ui.add(card, ui.text(localized(R.string.team_tools_scope), 11, MUTED), MATCH, WRAP);
            ui.gap(card, 12);
            LinearLayout actions = ui.row();
            ui.add(actions, ui.pill(localized(R.string.team_tools_allow), "edit", true,
                    () -> submitDecision(approval, true, null)), WRAP, 34);
            ui.gap(actions, 8);
            action(actions, localized(R.string.not_now), () -> submitDecision(approval, false, null));
            ui.add(card, actions, MATCH, WRAP);
            addApprovalCard(card, approval);
            return;
        }
        if (editing) {
            JSONArray steps = array(approval, "steps");
            StringBuilder files = new StringBuilder();
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.optJSONObject(i);
                JSONObject payload = step == null ? null : step.optJSONObject("payload");
                if (payload == null || payload.optString("path").isEmpty()) continue;
                if (files.length() > 0) files.append('\n');
                files.append(payload.optString("path"));
            }
            if (files.length() > 0) {
                TextView summary = ui.text(files, 12, MUTED);
                summary.setMaxLines(3);
                summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
                ui.gap(card, 5);
                ui.add(card, summary, MATCH, WRAP);
            }
        }
        ui.gap(card, 9);
        ui.add(card, ui.pill(editing ? localized(R.string.team_edit_review)
                        : question.isEmpty() ? localized(R.string.team_approval_review) : localized(R.string.your_answer),
                editing ? "edit" : null, true, () -> owner.presentApproval("chat", roomState, this::received)), WRAP, 34);
        addApprovalCard(card, approval);
    }

    private void actions() {
        String[] labels = {localized(R.string.team_discuss_action), localized(R.string.team_assign_action),
                localized(R.string.team_close_title)};
        ui.choose(localized(R.string.team_hub), labels, selected -> {
            if (selected == 0) {
                ui.ask(localized(R.string.team_discuss_action), localized(R.string.team_brief_hint), "", true,
                        brief -> submit("discuss", "", brief));
            } else if (selected == 1) {
                JSONArray members = array(team, "members");
                String[] names = new String[members.length()];
                for (int i = 0; i < names.length; i++) names[i] = displayName(members.optString(i));
                ui.choose(localized(R.string.team_choose_member), names,
                        index -> ui.ask(names[index], localized(R.string.team_assignment_hint), "", true,
                                brief -> submit("assign", members.optString(index), brief)));
            } else {
                closeTeam();
            }
        });
    }

    void closeTeam() {
        submit("close", "", localized(R.string.team_close_message));
    }

    private void submit(String action, String member, String brief) {
        if (session.isEmpty() || roomBusy || submitting || brief.trim().isEmpty()) return;
        if (brief.codePointCount(0, brief.length()) > 40000) {
            reply.setError(localized(R.string.use_up_to_40_000_characters_per));
            return;
        }
        submitting = true;
        sendButton.setEnabled(false);
        String message = brief.trim();
        owner.request("chat.team.send", json("session_id", session, "type", "dev", "text", message,
                "plan_mode", planMode, "team_mode", true, "request_id", java.util.UUID.randomUUID().toString(),
                "team_action", json("action", action, "member", member)), snapshot -> {
            submitting = false;
            if (!dialog.isShowing()) return;
            if ("route".equals(action) && reply.getText().toString().trim().equals(message)) reply.setText("");
            job = snapshot.optString("id");
            agents = new JSONArray();
            pendingScrollToEnd = true;
            received(snapshot);
            scroll.post(this::scrollToEnd);
        }, error -> {
            submitting = false;
            if (!dialog.isShowing()) return;
            roomError = error;
            render(false, -1);
        });
    }

    private void renderConversation(int priorMessageCount) {
        JSONArray mailbox = array(team, "mailbox");
        if (mailbox.length() == 0) {
            TextView empty = ui.text(localized(R.string.team_no_messages), 14, MUTED);
            ui.padding(empty, 0, 14);
            ui.add(body, empty, MATCH, WRAP);
        }
        for (int i = 0; i < mailbox.length(); i++) {
            JSONObject message = mailbox.optJSONObject(i);
            if (message == null) continue;
            String sender = message.optString("sender", "orbita");
            String recipient = message.optString("recipient");
            LinearLayout bubble = bubble(sender, recipient, message.optString("message"),
                    ui.time(message.optLong("ts")), find(message.optString("id")));
            if (priorMessageCount >= 0 && i >= priorMessageCount)
                ui.reveal(bubble, 8, Math.min(90, (i - priorMessageCount) * 35));
        }
        for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent == null || !isActive(agent)) continue;
            LinearLayout row = ui.row();
            ui.padding(row, 7, 0);
            ui.add(row, ui.runningDot(), 5, 5);
            ui.gap(row, 7);
            ui.flex(row, ui.text(ui.activity.getString(R.string.team_writing, displayName(agent.optString("title"))), 12, MUTED));
            action(row, localized(R.string.team_view_output), () -> navigate(agent.optString("id"), false));
            ui.add(body, row, MATCH, 38);
        }
    }

    private LinearLayout bubble(String sender, String recipient, String message, String timestamp, JSONObject task) {
        boolean outgoing = sender.equals("orbita") || sender.equals("user");
        LinearLayout wrap = ui.row();
        wrap.setGravity(outgoing ? Gravity.END : Gravity.START);
        LinearLayout bubble = ui.column();
        bubble.setBackground(ui.background(outgoing ? 0xff222222 : ITEM, 13, 0));
        ui.padding(bubble, 12, 9);
        LinearLayout heading = ui.row();
        heading.setGravity(Gravity.TOP);
        String name = sender.equals("user") ? localized(R.string.you) : displayName(sender);
        SpannableStringBuilder label = new SpannableStringBuilder(name);
        if (!recipient.isEmpty()) {
            label.append(" → ", new ForegroundColorSpan(MUTED), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            label.append(displayName(recipient), new ForegroundColorSpan(memberColor(recipient)),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        TextView author = ui.title(label, 15);
        author.setTextColor(memberColor(sender));
        ui.flex(heading, author);
        if (!timestamp.isEmpty()) {
            ui.gap(heading, 8);
            TextView time = ui.text(timestamp, 10, MUTED);
            time.setPadding(0, ui.dp(3), 0, 0);
            ui.add(heading, time, WRAP, WRAP);
        }
        ui.add(bubble, heading, MATCH, WRAP);
        ui.gap(bubble, 4);
        owner.addTeamMarkdown(bubble, message);
        if (task != null) {
            bubble.setOnLongClickListener(view -> {
                navigate(task.optString("id"), false);
                return true;
            });
        }
        if (outgoing) ui.gap(wrap, 42);
        ui.flex(wrap, bubble);
        if (!outgoing) ui.gap(wrap, 42);
        ui.add(body, wrap, MATCH, WRAP);
        ui.gap(body, 9);
        return wrap;
    }

    private int memberColor(String name) {
        JSONArray members = array(team, "members");
        for (int i = 0; i < members.length(); i++) {
            if (name.equals(members.optString(i))) return MEMBER_NAME_COLORS[i % MEMBER_NAME_COLORS.length];
        }
        return TEXT;
    }

    private TextView memberName(String name, int size) {
        TextView view = ui.title(displayName(name), size);
        view.setTextColor(memberColor(name));
        return view;
    }

    private void renderMembers() {
        JSONArray members = array(team, "members");
        java.util.HashSet<String> names = new java.util.HashSet<>();
        for (int i = 0; i < members.length(); i++) {
            String member = members.optString(i);
            names.add(member);
            JSONObject newest = null;
            for (int j = 0; j < agents.length(); j++) {
                JSONObject agent = agents.optJSONObject(j);
                if (agent == null || !member.equals(agent.optString("title"))) continue;
                if (newest == null || isActive(agent) || (!isActive(newest)
                        && agent.optLong("started_at") >= newest.optLong("started_at"))) newest = agent;
            }
            memberRow(member, newest);
        }
        for (int i = 0; i < agents.length(); i++) {
            JSONObject agent = agents.optJSONObject(i);
            if (agent != null && !names.contains(agent.optString("title"))) memberRow(agent.optString("title"), agent);
        }
    }

    private void memberRow(String name, JSONObject agent) {
        LinearLayout row = ui.row();
        ui.padding(row, 4, 0);
        TextView avatar = ui.title(name.isEmpty() ? "·" : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT), 13);
        avatar.setGravity(Gravity.CENTER);
        avatar.setTextColor(memberColor(name));
        avatar.setBackground(ui.background(ITEM, 20, BORDER));
        ui.add(row, avatar, 30, 30);
        ui.gap(row, 10);
        ui.flex(row, memberName(name, 14));
        String state = agent == null ? (team.optBoolean("closed") ? localized(R.string.mvp_team_closed)
                : localized(R.string.mvp_team_idle)) : stateLabel(agent.optString("state"));
        ui.add(row, ui.text(state, 12, MUTED), WRAP, WRAP);
        if (agent != null) {
            ui.gap(row, 6);
            ui.add(row, ui.icon("chevron", 12, MUTED), 20, 26);
            ui.clickable(row, 0, 8, 0, () -> navigate(agent.optString("id"), true));
        }
        ui.add(body, row, MATCH, 48);
        ui.add(body, ui.line(), MATCH, 1);
    }

    private void renderDetail(JSONObject agent) {
        String id = agent.optString("id");
        String state = stateLabel(agent.optString("state"));
        int duration = detail == null ? 0 : detail.optInt("duration_seconds");
        ui.add(body, ui.text(state + (duration > 0 ? " · " + duration + " s" : ""), 12, MUTED), MATCH, WRAP);
        String result = detail == null ? agent.optString("result") : detail.optString("output", agent.optString("result"));
        if (!result.isEmpty()) {
            ui.gap(body, 8);
            LinearLayout actions = ui.row();
            actions.setGravity(Gravity.END);
            ui.add(actions, ui.iconButton("copy", localized(R.string.copy_result), 15, () -> copyResult.accept(result)), 40, 35);
            ui.add(body, actions, MATCH, 35);
            owner.addTeamMarkdown(body, result);
        } else if (isActive(agent)) {
            ui.gap(body, 8);
            ui.add(body, ui.text(localized(R.string.mvp_waiting_output), 13, MUTED), MATCH, WRAP);
        }
        if (detail != null) {
            int edits = array(detail, "applied_checkpoints").length();
            if (edits > 0) {
                ui.gap(body, 6);
                ui.add(body, ui.text(ui.activity.getString(R.string.team_applied_edits, edits), 12, MUTED), MATCH, WRAP);
            }
        }
        String failure = detailError.isEmpty() ? agent.optString("error") : detailError;
        if (!failure.isEmpty()) {
            ui.gap(body, 10);
            ui.add(body, ui.text(failure, 12, ERROR), MATCH, WRAP);
        }
        JSONArray activity = detail == null ? null : detail.optJSONArray("activity");
        if (activity != null && activity.length() > 0) {
            ui.gap(body, 12);
            action(body, localized(R.string.ui_activity), () -> showActivity(activity));
        }
        String task = agent.optString("task");
        if (!task.isEmpty())
            action(body, localized(R.string.team_task_details), () -> new OrbitAssistantSheet.Builder(ui)
                    .setTitle(localized(R.string.team_task_details)).setMessage(task).show());
    }

    private void showActivity(JSONArray activity) {
        LinearLayout lines = ui.column();
        for (int i = 0; i < activity.length(); i++) {
            JSONObject item = activity.optJSONObject(i);
            if (item == null) continue;
            TextView title = ui.text(item.optString("name") + " · " + stateLabel(item.optString("state")), 12, MUTED);
            ui.padding(title, 2, 7);
            ui.add(lines, title, MATCH, WRAP);
        }
        new OrbitAssistantSheet.Builder(ui).setTitle(localized(R.string.ui_activity)).setView(lines).show();
    }

    private void action(LinearLayout panel, String label, Runnable invoke) {
        TextView button = ui.title(label, 12);
        button.setGravity(Gravity.CENTER_VERTICAL);
        ui.padding(button, 8, 0);
        ui.clickable(button, 0, 8, 0, invoke);
        ui.add(panel, button, WRAP, 38);
    }

    static String displayName(String name) {
        String value = name.replace('_', ' ').replace('-', ' ').trim();
        if (value.equalsIgnoreCase("orbita")) return "Órbita";
        return value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private void stop(String id) {
        if (!stoppingId.isEmpty()) return;
        stoppingId = id;
        render(false, -1);
        owner.request("chat.subagent.cancel", json("id", job, "subagent_id", id), reply -> {
            stoppingId = "";
            JSONArray latest = array(reply, "subagents");
            JSONObject roster = reply.optJSONObject("team");
            update(job, latest, roster == null ? team : roster);
            onUpdate.accept(latest);
        }, error -> {
            stoppingId = "";
            if (!dialog.isShowing()) return;
            render(false, -1);
            owner.toast(error);
        });
    }

    static boolean isActive(JSONObject agent) {
        String state = agent.optString("state");
        return state.equals("running") || state.equals("waiting_for_approval")
                || state.equals("stopping") || state.equals("paused_quota");
    }

    private static String stateLabel(String state) {
        switch (state) {
            case "pending": return localized(R.string.ui_pending);
            case "queued": return localized(R.string.in_line);
            case "running": return localized(R.string.running);
            case "waiting_for_approval": return localized(R.string.awaiting_approval);
            case "paused_quota": return localized(R.string.paused_by_quota_2);
            case "stopping": return localized(R.string.ui_stopping);
            case "completed": return localized(R.string.completed_4);
            case "failed": return localized(R.string.ui_failed);
            case "unknown": return localized(R.string.uncertain_outcome);
            case "rejected": return localized(R.string.ui_declined);
            case "cancelled":
            case "interrupted": return localized(R.string.interrupted);
            default: return state;
        }
    }
}
