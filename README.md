<p align="center">
  <img src="assets/hero.png" alt="Ringly — Smart Ring Voice Orchestration, Embedded Paseo Daemon & Health Suite for Android + Paseo" width="100%" />
</p>

<h1 align="center">Ringly</h1>

<p align="center">
  Open-source smart ring suite for SR116 (JiangYun) rings — combining the lightweight <strong>Ringly Android companion app</strong> (<code>android/</code>) and the <strong>Ringly Paseo plugin</strong> (<code>plugin/</code>) with live 2-way sync, unlimited simultaneous Paseo host connections & switching, hands-free voice orchestration, tap remapping, and LoraFit-free health tracking.
</p>

> Looking for the standalone on-phone Android Paseo daemon? It now lives in its own dedicated app: **[Paseolly](https://github.com/iolmoapp/paseolly)** — pair it as a host inside Ringly via `127.0.0.1:6767`.

---

## Repository Layout

| Path | Description |
| --- | --- |
| [`plugin/`](plugin/) | **Ringly Paseo Plugin** — submitted standalone to the Paseo Plugin Registry (`pluginPath: "plugin"`), containing only plugin code, manifest, overview, and screenshots. |
| [`android/`](android/) | **Ringly Android App** (`com.ringly.app`) — lightweight SR116 BLE GATT & HID controller, encrypted Keystore storage, Shizuku one-tap `READ_LOGS` grant, Health Connect export, and simultaneous multi-host Paseo Relay/Direct E2EE bridge. |

## Highlights

- **Unlimited Simultaneous Paseo Hosts:** Configure and stay connected to as many Paseo hosts as you like simultaneously (desktop Macs/PCs via Paseo Relay or Direct, plus an on-phone **[Paseolly](https://github.com/iolmoapp/paseolly)** daemon at `127.0.0.1:6767`). Hosts auto-pull their real Paseo hostname on connect, and selecting a host picks the ring Hold-to-Talk target without disconnecting the others.
- **`Switch Paseo Host` Ring Tap Action:** Assign `Switch Paseo Host` to any tap (`1×`–`4×`, `Hold Start`, `Hold End`) to cycle hosts hands-free. Every switch announces the new host **visually on screen** (floating Saturn flash pill with overlay permission, or Toast fallback) and **aloud via TTS** respecting your Voice Output Routing policy.
- **Smart Audio I/O Priority:** Reorder microphone fallback (**Smart Ring Mic → Earbuds Mic [verified mic detection] → Phone Mic**) and voice output routing (**Earbuds Only**, **Always with Speaker fallback**, or **Never**), supporting Italian and English.
- **Searchable Models, Accounts & Session Lifecycle:** Search & filter across Paseo harnesses (`claude`, `codex`, `opencode`, `pi`, `antigravity`, `gemini`), select signed-in Google accounts (read-only from host provider logins), choose the dedicated `Ringly` session project (`/` default), and auto-archive or permanently delete idle `Ringly` chats after a configurable timeout counted from the agent's last reply.
- **Live 2-Way Sync (1-to-1 Saturn UI):** Every setting, model, account, tap remap, lock-screen toggle, and health interval syncs instantly between the Ringly Android app and the active Paseo host (phone app is authoritative on reconnect).
- **Physical Tap Remapping (Hold, 1×–4×) & Tasker Intents:** Remap taps to `Switch Paseo Host`, Media controls, Ring Status readout, or Tasker broadcasts (`com.ringly.TAP_1..4`, `HOLD_START`, `HOLD_END`, `HOST_SWITCHED`), with optional **Taps (1×–3×) only when screen is locked** mode (4× & Hold always active) and **one-tap Shizuku `READ_LOGS` grant** (zero PC required).
- **Full LoraFit Health Replacement:** Unified **Vitals** section combining **Heart Rate** (Min/Avg/Max) and **Blood Oxygen (SpO2)** into one `Measure Now` flow and single chronological records, anchored auto-measure timer, **Daily Steps** & stacked **Sleep** charts, indefinite **Find Ring** LED beeping (`Find Ring` ↔ `Stop`), persistent health notification, and automatic daily **Android Health Connect** export.
- **Zero Hardcoded Credentials:** All Paseo pairing URLs and daemon passwords live strictly on-device in Android Keystore (`EncryptedSharedPreferences`, AES256-GCM).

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

1. Download the latest **`Ringly-v*.apk`** from [GitHub Releases](https://github.com/iolmoapp/ringly/releases/latest) (Android 8.0+ / API 26+, ARM64).
2. Open **Ringly**, grant Bluetooth, Microphone, and Notification permissions, and let it connect to your `SR116` smart ring.
3. Under **Platforms → Paseo Hosts**, paste your Paseo Relay pairing URL (or `127.0.0.1:6767` if running **[Paseolly](https://github.com/iolmoapp/paseolly)** on-phone), and tap **+ Add Host** to connect additional hosts simultaneously.
4. *(Optional)* Assign **Switch Paseo Host** to any tap in **Settings** (and optionally tap **Grant** on **Host Switch Flash Banner Overlay** for the floating pill over other apps).
5. *(Optional, for global background 1×–3× physical tap capture without AccessibilityService)* Grant `READ_LOGS` **once** (persists across reboots and in-place updates):
   - **No PC (Shizuku):** Start [Shizuku](https://shizuku.rikka.app/) via Wireless Debugging, open **Ringly → Settings → SR116 Ring Hardware**, and tap **Grant via Shizuku**. *(Once granted, Shizuku does not need to stay running after reboot.)*
   - **With PC (USB ADB):**
     ```bash
     adb shell pm grant com.ringly.app android.permission.READ_LOGS
     ```

## Tasker Integration

Enable **Broadcast Tasker intents** under **Settings → Ring Button & Tap Remapper**:

1. Open **Tasker → Profiles → `+` → Event → System → Intent Received**.
2. Set **Action** to `com.ringly.TAP_1` (or `com.ringly.TAP_2`, `com.ringly.TAP_3`, `com.ringly.TAP_4`, `com.ringly.HOLD_START`, `com.ringly.HOLD_END`, `com.ringly.HOST_SWITCHED`, `com.ringly.GESTURE`).
3. Link any Task. Optional intent variables: `%tap_count`, `%host_id`, `%host_name`, `%is_local`, `%gesture`, `%action`, `%ring_name`, `%battery`, `%steps`, `%hr`, `%connected`.

## Building from Source

### Paseo Plugin (`plugin/`)
```bash
cd plugin
npm install
npm run typecheck
```

### Android App (`android/`)
```bash
# 1. Build embedded Paseo Relay/Direct E2EE WebView bridge
cd android/bridge && npm install && npm run build && cd ..

# 2. Run unit tests and assemble lightweight APK (~5 MB)
./gradlew testDebugUnitTest assembleDebug
```

## License

MIT License — Copyright (c) 2026 Olmo Pallaroni. See [LICENSE](LICENSE).
