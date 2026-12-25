<p align="center">
  <img src="assets/hero.png" alt="Ringly — Smart Ring Voice Orchestration & Health Telemetry for Paseo" width="100%" />
</p>

<h1 align="center">Ringly</h1>

<p align="center">
  Hands-free smart ring voice orchestration, live 2-way <a href="https://github.com/iolmoapp/MyRing">MyRing</a> companion sync, and chronological health telemetry for <a href="https://paseo.sh">Paseo</a>.
</p>

---

## Features

- **Hands-Free Smart Ring Voice Orchestration:** Hold your smart ring button via [MyRing](https://github.com/iolmoapp/MyRing) to speak directly to Paseo agents in Italian or English and hear concise replies in your earbuds.
- **Dedicated `Ringly` Workspace & Session Lifecycle:** Creates a clean `Ringly` workspace and `Ringly` chat in your chosen Paseo project (`/` by default), with a synced idle countdown that automatically **archives** or **permanently deletes** expired sessions so the next voice request starts fresh.
- **Searchable Multi-Harness Model & Account Picker:** Search and filter live Paseo models across `claude`, `codex`, `opencode`, `pi`, `antigravity`, and `gemini`, choose dynamic per-model thinking levels, and pick signed-in Google accounts (multi-account via Antigravitly or native host email fallback).
- **Live 2-Way Sync with MyRing:** Every platform priority change, mic/output routing preference, model/thinking/account switch, tap remapping, lock-screen-only tap toggle, and periodic health interval syncs instantly in both directions — with MyRing treated as the source of truth on reconnect.
- **Chronological Health Charts & Remote Ring Actions:** View interactive Min/Avg/Max Heart Rate & Blood Oxygen bars, daily Steps, and stacked Sleep stages, trigger on-demand measurements with live `Measuring...` status, export to Android Health Connect, and toggle indefinite `Find Ring` LED beeping remotely.
- **Zero Persisted Transcripts & Zero Hardcoded Secrets:** API keys and Paseo Relay pairing URLs never leave the phone's Android Keystore.

<p align="center">
  <img src="assets/platforms.png" alt="Ringly Platforms & Searchable Model Picker" width="49%" />
  <img src="assets/health-charts.png" alt="Ringly Chronological Health Charts & Tap Remapper" width="49%" />
</p>

## Installation

### From Paseo Plugin Registry

```bash
paseo plugin add iolmoapp/ringly
```

### Direct from GitHub

```bash
paseo plugin add git:iolmoapp/ringly
```

### Pair with MyRing (Android)

1. Download the latest `MyRing-v1.0.0.apk` from [iolmoapp/MyRing Releases](https://github.com/iolmoapp/MyRing/releases).
2. Open **MyRing → Platforms → Paseo Relay**, paste your Paseo pairing URL, and tap **Connect**.
3. Open **Ringly** in Paseo's sidebar or Command Center (`Open Ringly`).

## Privacy & Data

- Health telemetry and synced settings are stored locally at `$PASEO_HOME/plugin-data/ringly/state.json`.
- Voice transcripts and chat histories are not persisted in Ringly's plugin store.
- Google account detection reads public email metadata only (never OAuth tokens or API keys).

## License

MIT License — Copyright (c) 2026 Olmo Pallaroni. See [LICENSE](LICENSE).
