<p align="center">
  <img src="assets/hero.png" alt="Ringly — Smart Ring Voice Orchestration & Health Suite for Android + Paseo" width="100%" />
</p>

<h1 align="center">Ringly</h1>

<p align="center">
  Open-source smart ring suite for SR116 (JiangYun) rings — combining the <strong>Ringly Android companion app</strong> (<code>android/</code>) and the <strong>Ringly Paseo plugin</strong> (<code>plugin/</code>) with live 2-way sync, hands-free voice orchestration, tap remapping, and LoraFit-free health tracking.
</p>

---

## Repository Layout

| Path | Description |
| --- | --- |
| [`plugin/`](plugin/) | **Ringly Paseo Plugin** — submitted standalone to the Paseo Plugin Registry (`pluginPath: "plugin"`), containing only plugin code, manifest, overview, and screenshots. |
| [`android/`](android/) | **Ringly Android App** (`com.ringly.app`) — SR116 BLE GATT & HID controller, encrypted Keystore storage, Shizuku one-tap `READ_LOGS` grant, Health Connect export, and embedded Paseo Relay E2EE bridge. |

## Highlights

- **Hold-to-Talk Multi-Platform Voice Router:** Press and hold the smart ring button to speak in Italian or English and hear concise spoken replies in your earbuds. Enable/disable and reorder priority across **Paseo Relay**, **Phone Gemini Assistant**, and **Gemini API** (`gemini-4-neon`, `gemini-4-carbon`, `gemini-4-hydrogen`, `gemini-4-helium`, Gemini 3 / 2.5 + thinking levels).
- **Smart Audio I/O Priority:** Reorder microphone fallback (**Smart Ring Mic → Earbuds Mic [verified mic detection] → Phone Mic**) and voice output routing (**Earbuds Only**, **Always with Speaker fallback**, or **Never**).
- **Searchable Models, Accounts & Session Lifecycle:** Search & filter across Paseo harnesses (`claude`, `codex`, `opencode`, `pi`, `antigravity`, `gemini`), select signed-in Google accounts (read-only from Antigravitly or native host Gemini/Antigravity sign-in), choose the dedicated `Ringly` session project (`/` default), and auto-archive or permanently delete idle `Ringly` chats after a configurable timeout.
- **Live 2-Way Sync (1-to-1 Saturn UI):** Every setting, model, account, tap remap, lock-screen toggle, and health interval syncs instantly between the Ringly Android app and Paseo (phone app is authoritative on reconnect).
- **Physical Tap Remapping (Hold, 1×–4×) & Tasker Intents:** Remap taps to Media controls, Voice Assistant, Ring Status readout, or Tasker broadcasts (`com.ringly.TAP_1..4`, `HOLD_START`, `HOLD_END`), with optional **Taps only when screen is locked** mode and **one-tap Shizuku `READ_LOGS` grant** (zero PC required).
- **Full LoraFit Health Replacement:** Unified **Vitals** section combining **Heart Rate** (Min/Avg/Max) and **Blood Oxygen (SpO2)** into one `Measure Now` flow and single chronological records, anchored auto-measure timer that resets from every manual measurement, **Daily Steps** & stacked **Sleep** charts, indefinite **Find Ring** LED beeping (`Find Ring` ↔ `Stop`), persistent health notification that auto-reappears while connected and stays hidden when offline, and automatic daily **Android Health Connect** export.
- **Zero Hardcoded Credentials:** Pairing URLs and Gemini API keys live strictly on-device in Android Keystore (`EncryptedSharedPreferences`, AES256-GCM).

## Screenshots

<p align="center">
  <img src="plugin/assets/hero.png" alt="Ringly Orbit & Health Overview" width="49%" />
  <img src="plugin/assets/platforms.png" alt="Ringly Platforms, Searchable Models, Accounts & Session Lifecycle" width="49%" />
</p>
<p align="center">
  <img src="plugin/assets/health-charts.png" alt="Ringly Health Charts, Tap Remapping & Tasker Quick Setup" width="72%" />
</p>

## Quick Start

### 1. Install the Ringly Paseo Plugin

```bash
# From the Paseo Plugin Registry
paseo plugin install iolmoapp/ringly

# Or directly from the plugin/ subfolder on GitHub
paseo plugin install github:iolmoapp/ringly:plugin --ref main
```

### 2. Install the Ringly Android App

1. Download the latest **`Ringly-v*.apk`** from [GitHub Releases](https://github.com/iolmoapp/ringly/releases/latest) (Android 8.0+ / API 26+).
2. Open **Ringly**, grant Bluetooth, Microphone, and Notification permissions, and let it connect to your `SR116` smart ring.
3. Pair with Paseo under **Platforms → Paseo Relay** by pasting your Paseo pairing URL and tapping **Connect**.
4. *(Optional, for global background 1×–3× physical tap capture without AccessibilityService)* Grant `READ_LOGS` **once** (persists across reboots and in-place updates):
   - **No PC (Shizuku):** Start [Shizuku](https://shizuku.rikka.app/) via Wireless Debugging, open **Ringly → Settings → SR116 Ring Hardware**, and tap **Grant via Shizuku**. *(Once granted, Shizuku does not need to stay running after reboot.)*
   - **With PC (USB ADB):**
     ```bash
     adb shell pm grant com.ringly.app android.permission.READ_LOGS
     ```

## Tasker Integration

Enable **Broadcast Tasker intents** under **Settings → Ring Button & Tap Remapper**:

1. Open **Tasker → Profiles → `+` → Event → System → Intent Received**.
2. Set **Action** to `com.ringly.TAP_1` (or `com.ringly.TAP_2`, `com.ringly.TAP_3`, `com.ringly.TAP_4`, `com.ringly.HOLD_START`, `com.ringly.HOLD_END`, `com.ringly.GESTURE`).
3. Link any Task. Optional intent variables: `%tap_count`, `%gesture`, `%action`, `%ring_name`, `%battery`, `%steps`, `%hr`, `%connected`.

## Building from Source

### Paseo Plugin (`plugin/`)
```bash
cd plugin
npm install
npm run typecheck
```

### Android App (`android/`)
```bash
# 1. Build embedded Paseo Relay E2EE WebView bridge
cd android/bridge && npm install && npm run build && cd ..

# 2. Run unit tests and assemble APK
./gradlew testDebugUnitTest assembleDebug
```

## License

MIT License — Copyright (c) 2026 Olmo Pallaroni. See [LICENSE](LICENSE).
