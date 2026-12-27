Ringly connects the Ringly Android smart ring companion app to Paseo for hands-free push-to-talk voice orchestration, live two-way ring configuration sync, and chronological ring health telemetry.

## How it works

When the user presses and holds the button on a supported BLE smart ring paired with the [Ringly Android app](https://github.com/iolmoapp/ringly/releases), the phone streams PCM16 audio over Paseo Relay to Ringly's daemon RPC (`ringly.ptt.start`). Ringly transcribes speech via Paseo's configured speech-to-text backend, routes the transcript to a dedicated `Ringly` workspace and `Ringly` agent session in the selected Paseo project (default `/`), and returns a concise spoken reply (with optional server-side text-to-speech or on-phone neural TTS in Italian or English).

All Paseo Relay, Gemini Assistant preferences, and ring settings made in either the Paseo plugin or the Ringly Android app sync bidirectionally in real time over Paseo's plugin subscription stream (`ringly.events`), with the phone app treated as the source of truth when reconnecting after being offline. Gemini Assistant runs standalone inside the Android app with on-phone Google sign-in; its account field is read-only in Paseo so Paseo never accesses or exports Google session cookies. When an idle Ringly chat passes the configured countdown timeout after the agent finishes its last message, Ringly either archives or permanently deletes the session. On the next voice request, if no Ringly chat is open, Ringly reuses the existing active or archived `Ringly` workspace in that project (keeping older sessions archived) instead of creating duplicate workspaces, and only creates a new `Ringly` workspace if none exists.

## Setup

1. Enable Ringly in Paseo and pair the [Ringly Android companion app](https://github.com/iolmoapp/ringly/releases) using your Paseo Relay pairing URL (stored encrypted in Android Keystore on the phone).
2. Open the Ringly screen from the Paseo sidebar or Command Center to inspect ring telemetry (`Orbit`), configure platform priority, searchable agent models, account selection, thinking level, project path, and idle chat expiry (`Platforms`), or customize ring tap mappings and Tasker intents (`Settings`).
3. Optional: configure speech-to-text and text-to-speech preferences in Paseo's Voice Mode settings or under Settings > Plugins > Ringly.

Supported daemon operating systems: macOS, Linux, and Windows.
Supported Paseo clients: Desktop, Web, iOS, and Android.
Minimum Paseo version: 0.22.4.
Full setup instructions and Android APK releases are in the [README](https://github.com/iolmoapp/ringly#readme).

## Capabilities, data, and limits

- Exposes plugin RPCs (`ringly.ptt.start`, `ringly.ptt.turn`, `ringly.ptt.get_turn`, `ringly.health.sync`, `ringly.health.summary`, `ringly.status`, `ringly.settings.get`, `ringly.settings.update`, `ringly.ring.command`, `ringly.providers.list`, `ringly.skillsly.export`, `ringly.mcpsly.export`, `ringly.speech.synthesize`) and a live event stream (`ringly.events`).
- Registers the `ringly_get_health` agent tool on Ringly's orchestrator session so voice prompts can answer questions about battery, steps, heart rate, blood oxygen, and sleep history synced from the ring.
- Discovers available Paseo models across configured harnesses (`claude`, `codex`, `opencode`, `pi`, `antigravity`, `gemini`) and reads signed-in Google account emails read-only (from Antigravitly metadata when present, or the host's Gemini CLI / Antigravity login status) without reading or transmitting cookies, OAuth tokens, or API keys.
- When the user explicitly taps Sync from Paseo in the Android app (and only if Skillsly or MCPsly is enabled in Paseo), `ringly.skillsly.export` returns plain Markdown skill definitions and enabled defaults from `~/.agents/skills`, and `ringly.mcpsly.export` returns non-secret remote HTTP/SSE MCP server URLs, descriptions, and enabled defaults from `~/.agents/mcps/mcp.json` with all headers, OAuth secrets, environment variables, and query tokens stripped.
- Stores synced settings and ring health history locally under `$PASEO_HOME/plugin-data/ringly/state.json`. Voice transcripts and conversation histories are not persisted in Ringly's state file.
- Sends voice transcripts and tool outputs to whichever Paseo agent provider and model the user selects, and sends audio to Paseo's configured local or OpenAI speech-to-text engine. When idle expiry action is set to permanent delete, Ringly invokes `paseo agent delete` for the expired Ringly agent ID and archives its workspace.
- Ringly does not download or install external software automatically.
