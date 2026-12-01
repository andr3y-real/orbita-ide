# Órbita IDE

Órbita is a local, agent-powered IDE for Android and Termux. The native Java app connects to a Python bridge on your phone for coding assistance, a PTY terminal, Git, atomic checkpoints, and SQLite memory.

![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-111019?style=flat-square)
![Native Java UI](https://img.shields.io/badge/UI-Native%20Java-111019?style=flat-square)
![Python 3 bridge](https://img.shields.io/badge/Bridge-Python%203%20%2F%20Termux-111019?style=flat-square)
![Version 1.0.13](https://img.shields.io/badge/Version-1.0.13-111019?style=flat-square)
![GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-111019?style=flat-square)

<p align="center">
  <img src="docs/demo.gif" width="320" alt="Órbita IDE demo on Android" />
</p>

<div align="center">
  <table>
    <tr>
      <td align="center">
        <img src="docs/print-dev.png" width="240" alt="Dev mode" /><br />
        <sub><b>Dev mode</b></sub>
      </td>
      <td align="center">
        <img src="docs/print-preview.png" width="240" alt="Local preview" /><br />
        <sub><b>Local preview</b></sub>
      </td>
      <td align="center">
        <img src="docs/print-modelos.png" width="240" alt="Providers and quotas" /><br />
        <sub><b>Providers and quotas</b></sub>
      </td>
    </tr>
  </table>
</div>

**The v1.0.13 APK defaults to English.** The Android interface switches to Portuguese automatically when your device language is Portuguese. The Termux installer uses English.

## Quick start

> [!IMPORTANT]
> **Updating to v1.0.13? Update the Termux bridge too.** If **Import from phone** shows “Send the request as JSON” or “Envie o pedido como JSON”, an older bridge is still running. Follow the [upgrade steps](#updating-from-an-older-version) below.

1. Install [Orbita-IDE-1.0.13.apk](https://github.com/andr3y-real/orbita-ide/releases/download/v1.0.13/Orbita-IDE-1.0.13.apk) on Android 8.0 or newer.
2. Install [Termux](https://termux.dev/). Open Órbita, advance to the **Termux** step, tap **Copy command**, and paste it into Termux. You can also run it directly.

   ```bash
   curl -fsSL https://raw.githubusercontent.com/andr3y-real/orbita-ide/v1.0.13/install.sh | bash -s -- --allow-app
   ```

3. Under **Providers**, import a provider from `models.dev`, enter an OpenAI-compatible base URL, or connect an Antigravity account. You can skip provider setup and open the IDE. Chat and Dev can use separate models.

The installer downloads the matching bridge source, installs Python and Git if needed, and opens Órbita when the bridge is ready. If Android does not open the app, choose **Manual pairing** and paste the link or JSON printed in Termux.

With `--allow-app`, Órbita can restart the bridge from the app. Android may ask for permission on the first restart. If you use an older setup with automatic recovery disabled, enable it from the recovery dialog and follow the Termux instructions.

### Updating from an older version

Finish any workspace tasks that are still running. If you started the bridge in a Termux tab, stop it there with **Ctrl+C**. If the installer started it in the background with the default settings, run this in Termux to stop it and wait for it to exit.

```bash
bridge_pattern='[/]orbita_server[.]py --state .*/[.]local/share/orbita-ide/state( |$)'
pkill -TERM -f "$bridge_pattern"
while pgrep -f "$bridge_pattern" >/dev/null; do sleep 1; done
```

Then go to the Termux home directory and run the installer for this release.

```bash
cd ~
curl -fsSL https://raw.githubusercontent.com/andr3y-real/orbita-ide/v1.0.13/install.sh | bash -s -- --allow-app
```

Run this upgrade from your home directory because the installer uses the local source when you run it inside a checkout. If you maintain your own clone, update it to `v1.0.13` before running `bash install.sh` there.

### Install from a checkout

Run `bash install.sh` from the repository root to use the local checkout. Add `--allow-app` to enable automatic recovery in Termux. The installer saves the checkout path for future restarts.

You can also run `bridge/orbita_server.py` directly.

| Option | Default | Purpose |
| --- | --- | --- |
| `--port` | `8766` | Local bridge port. You can also set `ORBITA_PORT`. |
| `--state` | `~/.local/share/orbita-ide/state` | Directory for SQLite databases, caches, and the token. |
| `--root` | Órbita checkout | Allow a workspace root. Repeat the option to add more roots. |
| `--export-pairing` | | Export the pairing JSON and exit. |

## Features

### What’s new in v1.0.13

- Fixed a callback collision that discarded gallery selections.
- **Attach file** opens the Android document picker in Chat and Dev. It sends UTF-8 text files, including Python scripts, as chat context.
- **Import from phone** copies ZIP archives and other file formats into the selected Dev workspace folder. It preserves the original bytes and refuses to overwrite an existing file.

### Agent tools

- **Plan mode** adds a read-only planning phase with multi-step questions, Markdown review, revision requests, and explicit approval before implementation. The execution checklist uses the available chat width and updates without replaying its entrance animation.
- **Monitor** streams shell output or WebSocket events in the background. Events wake the agent as they arrive. Open the live log from chat, set a timeout, or stop the watch when you have what you need.
- **MCP resources** can be listed and read by URI. The agent can refresh the tools of one configured server or all configured servers while the bridge is running.
- **Project skills and hooks** let you review and save reusable workflows under `.orbita/skills/` and run local commands at `PreToolUse`, `PostToolUse`, and `Stop`.
- **Diff review** groups changes by file, shows old and new line numbers, highlights additions green and removals red, and scrolls in both directions while the approval buttons stay visible.
- **Response language** follows the current request or an explicit language preference. Labels introduced by the latest update are in English.

### Coding agent

- Review file edits, commits, builds, tests, and terminal commands before they run. You can enable automatic approval in Settings.
- Restore a round with `chat.round.undo` or rewind the conversation and its file changes together with `chat.rewind`. The agent verifies file hashes and stores atomic checkpoints in SQLite.
- Send new instructions while the agent is working. It can run up to three isolated subagents, each with its own cancellation control.
- Use Git worktrees under `.orbita-worktrees/` and set project instructions in `ORBITA.md`.

### Development tools

- Browse projects, read files with line numbers, search by text or regex, and edit with revision checks. The file browser also supports revisions, trash, and archives.
- Run multiple interactive Termux PTY sessions with output history, interrupt support, and secret redaction.
- Inspect Git status and diffs, stage individual changes, switch or create branches, commit, and sync.
- Preview loopback sites in a WebView with port detection and send screenshots to Chat.

### Providers and context

- Configure independent providers and models for Chat and Dev. OpenAI-compatible endpoints support SSE streaming and tool calls through `/v1/chat/completions`, with model discovery through `/v1/models`.
- Import providers from the cached `models.dev` catalog and see context windows, reasoning and tool support, and cost estimates.
- Connect multiple Google accounts through OAuth with PKCE S256. Choose a reasoning level, view quota, and switch accounts automatically on HTTP 429.
- Track reported token usage per turn and session, with an estimate when the provider omits usage. Context limits use the first available value from the manual override, provider model listing, provider metadata, `models.dev`, built-in defaults, and 128k.
- Compact older turns into a structured technical summary while keeping recent messages available.

### Local memory

Órbita combines SQLite FTS5, deterministic 128-dimensional embeddings, reciprocal rank fusion, time decay, and an entity graph. Memory is scoped to personal conversations or a project folder. The bridge can expose its memory operations through MCP over stdio and connect to external MCP servers using JSON-RPC 2.0.

## Architecture and security

The Android client runs the UI in native Java and connects to the Python bridge at `127.0.0.1:8766`. The bridge serves `POST /v1/orbita/<action>` and SSE streams. It stores jobs, events, idempotency receipts, and checkpoints in SQLite WAL so work can resume after a restart.

- The bridge binds to loopback and filters cross-site requests using `Origin` and `Sec-Fetch-Site`.
- The local bearer token is stored in `bridge.token` with mode `0600`. The Android client encrypts its copy with AES-GCM through AndroidKeyStore.
- Android backup is disabled. The app allows cleartext HTTP only for `localhost`, `127.0.0.1`, and `::1`.
- Workspace operations check for path traversal, out-of-scope symlinks, and protected files. Web fetches and downloads block private and local addresses on resolution and redirects.

## Build from source

The Android build uses `aapt2`, `ecj.jar`, `d8.jar`, `apksigner.jar`, and `android.jar`. You can build from Termux without Gradle.

### Unsigned test build

```bash
bash android-native/build-apk.sh --compile-only
```

### Signed build

Set the signing environment variables or put them in `~/.config/orbita-ide-build/credentials.json`.

```json
{
  "ORBITA_IDE_SIGNING_KEY": "/path/to/your-key.p12",
  "ORBITA_IDE_KS_PASS": "keystore-password",
  "ORBITA_IDE_KEY_PASS": "key-password",
  "ORBITA_IDE_KEY_ALIAS": "key-alias"
}
```

```bash
bash android-native/build-apk.sh
```

The build aligns and signs the APK, then checks it with `apksigner verify` and `aapt2 dump badging`. The output is `android-native/build/Orbita-IDE-1.0.13.apk`.

## Tests

```bash
python3 -m unittest discover -s bridge/tests -v
javac -d /tmp/orbita-md-test \
  android-native/src/com/orbita/ide/OrbitActivityRequests.java \
  android-native/src/com/orbita/ide/OrbitChatMarkdown.java \
  android-native/src/com/orbita/ide/OrbitUnifiedDiff.java \
  android-native/tests/ActivityRequestsTest.java \
  android-native/tests/ChatMarkdownTest.java \
  android-native/tests/UnifiedDiffTest.java
java -cp /tmp/orbita-md-test com.orbita.ide.ActivityRequestsTest
java -cp /tmp/orbita-md-test com.orbita.ide.ChatMarkdownTest
java -cp /tmp/orbita-md-test com.orbita.ide.UnifiedDiffTest
```

## Local agent tools

Use **Monitor** in chat to follow a shell command or WebSocket. The card shows the live output and has a **Stop monitor** action. Project skills live in `.orbita/skills/<name>/SKILL.md`. Review and approve a proposed skill to save it.

Put command hooks in `~/.config/orbita-ide/hooks.json`. The bridge reads the file at each lifecycle event. This configuration runs a project script after `edit_file` or `edit_files`.

```json
{
  "projects": {
    "/absolute/project/path": {
      "PostToolUse": [{
        "matcher": "edit_file|edit_files",
        "hooks": [{"type": "command", "command": "sh scripts/check.sh", "timeout": 30}]
      }]
    }
  }
}
```

The hook receives the event as JSON on stdin. `PreToolUse` can block an action with exit status 2 or return `hookSpecificOutput.updatedInput`. `Stop` receives `stop_hook_active` so its script can tell whether it already asked the agent to continue.

## Repository layout

| Path | Contents |
| --- | --- |
| `android-native/src/com/orbita/ide/` | Native UI, Android integration, and bridge client |
| `android-native/res/values/strings.xml` | Default English interface strings |
| `android-native/res/values-pt/strings.xml` | Portuguese interface strings |
| `android-native/tools/` | APK build, signing, and alignment |
| `bridge/orbita_server.py` | Loopback HTTP/SSE server and RPC routing |
| `bridge/local_engine.py` | Local job scheduler and subagents |
| `bridge/agent_runner.py` | Agent prompts, tool calls, approvals, and steering |
| `bridge/agent_checkpoints.py` | Atomic edits, diffs, and rollback |
| `bridge/workspace_ops.py` | Files, PTY, builds, Git, preview, and audit |
| `bridge/token_usage.py` | Token accounting and context compaction |
| `bridge/memory_core/` | SQLite memory and MCP |

## Local data

By default, the bridge stores its data under `~/.local/share/orbita-ide/state`. Pass `--state` to use a different directory.

| File | Contents |
| --- | --- |
| `orbita.sqlite3` | Projects, sessions, jobs, messages, schedules, and usage |
| `workspace.sqlite` | Workspaces, revisions, processes, builds, and checkpoints |
| `google-accounts.sqlite3` | Google accounts, failover, and reasoning settings |
| `external_providers.json` | OpenAI-compatible providers, favorites, and context overrides |
| `models_dev_cache.json` | Local `models.dev` catalog, cached for seven days |
| `orbita-memory/*.sqlite` | Personal and project memory databases |
| `bridge.token` | Local authentication token |

## Google sign-in

Google sign-in is optional and experimental. It uses a default OAuth client in the bridge and depends on external endpoints. For continued use, you can configure your own API key with Google AI Studio, OpenRouter, DeepSeek, Groq, or another OpenAI-compatible provider.

To supply your own Google OAuth client, pass a JSON file via `--google-oauth-client` or set `ORBITA_GOOGLE_CLIENT_ID` and `ORBITA_GOOGLE_CLIENT_SECRET`.

## License

Órbita IDE is distributed under the GNU General Public License v3.0. See [LICENSE](LICENSE).
