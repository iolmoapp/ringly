import { DaemonClient } from "@getpaseo/client/internal/daemon-client";
import { parseConnectionOfferFromUrl } from "@getpaseo/protocol/connection-offer";
import { buildRelayWebSocketUrl, parseRelayConnectionUri } from "@getpaseo/protocol/daemon-endpoints";

declare global {
  interface Window {
    AndroidBridge?: {
      onConnectionState(state: string, detail: string): void;
      onPttStarted(turnId: string, transcript: string, status: string, error: string): void;
      onPttCompleted(payloadJson: string): void;
      onHealthSynced(payloadJson: string): void;
      onPaseoModels(payloadJson: string): void;
      onSkillsImportedFromPaseo(payloadJson: string): void;
      onMcpsImportedFromPaseo(payloadJson: string): void;
      onRemoteSettingsSynced(payloadJson: string, source: string): void;
      onRingCommand(command: string): void;
      onLog(level: string, message: string): void;
    };
    RinglyBridge: typeof bridgeApi;
  }
}

let client: DaemonClient | null = null;
let eventSub: { release?: () => Promise<void> } | null = null;
let resubTimer: ReturnType<typeof setTimeout> | null = null;
let currentState = "disconnected";
let currentTarget = "";

function emitLog(level: string, message: string) {
  try {
    window.AndroidBridge?.onLog(level, message);
  } catch {
    // ignore outside Android
  }
}

function emitState(state: string, detail = "") {
  currentState = state;
  try {
    window.AndroidBridge?.onConnectionState(state, detail);
  } catch {
    // ignore outside Android
  }
}

interface ParsedEndpoint {
  wsUrl: string;
  password?: string;
  e2ee?: {
    enabled: boolean;
    daemonPublicKeyB64: string;
    minimumSecurityMode?: "protected";
  };
  label: string;
}

function parseTarget(rawInput: string, passwordOverride?: string): ParsedEndpoint {
  const input = rawInput.trim();
  if (!input) throw new Error("Empty Paseo pairing URL or endpoint");

  // 1. Official Paseo pairing offer URL: https://app.paseo.sh/#offer=... or paseo://pair#offer=...
  if (input.includes("#offer=")) {
    const offer = parseConnectionOfferFromUrl(input);
    if (!offer) throw new Error("Invalid Paseo pairing offer URL");
    const useTls = offer.relay.useTls ?? offer.relay.endpoint.endsWith(":443");
    const wsUrl = buildRelayWebSocketUrl({
      endpoint: offer.relay.endpoint,
      serverId: offer.serverId,
      routeId: offer.v === 3 ? offer.relay.routeId : undefined,
      role: "client",
      useTls,
    });
    return {
      wsUrl,
      password: passwordOverride || undefined,
      e2ee: {
        enabled: true,
        daemonPublicKeyB64: offer.daemonPublicKeyB64,
        minimumSecurityMode: offer.minimumSecurityMode,
      },
      label: `Relay (${offer.relay.endpoint})`,
    };
  }

  // 2. Relay connection URI: relay://... or #connect=relay://...
  if (input.startsWith("relay:") || input.includes("#connect=relay:")) {
    const parsed = parseRelayConnectionUri(input);
    const offer = parsed.offer;
    const useTls = offer.relay.useTls ?? offer.relay.endpoint.endsWith(":443");
    const wsUrl = buildRelayWebSocketUrl({
      endpoint: offer.relay.endpoint,
      serverId: offer.serverId,
      routeId: offer.v === 3 ? offer.relay.routeId : undefined,
      role: "client",
      useTls,
    });
    return {
      wsUrl,
      password: passwordOverride || parsed.password,
      e2ee: {
        enabled: true,
        daemonPublicKeyB64: offer.daemonPublicKeyB64,
        minimumSecurityMode: offer.minimumSecurityMode,
      },
      label: `Relay (${offer.relay.endpoint})`,
    };
  }

  // 3. Direct ws:// or wss:// endpoint (LAN / adb reverse / Tailscale)
  if (input.startsWith("ws://") || input.startsWith("wss://")) {
    const normalized = input.endsWith("/ws") ? input : `${input.replace(/\/+$/, "")}/ws`;
    return {
      wsUrl: normalized,
      password: passwordOverride || undefined,
      label: normalized,
    };
  }

  // 4. Bare host:port
  return {
    wsUrl: `ws://${input.replace(/\/+$/, "")}/ws`,
    password: passwordOverride || undefined,
    label: input,
  };
}

function scheduleResubscribe(c: DaemonClient) {
  if (resubTimer || client !== c) return;
  resubTimer = setTimeout(() => {
    resubTimer = null;
    if (client === c && !eventSub) {
      attachEvents(c);
    }
  }, 1500);
}

function attachEvents(c: DaemonClient) {
  if (eventSub || client !== c) return;
  try {
    const sub = c.observePluginRpc("ringly", "ringly.events", {});
    eventSub = sub;
    sub.subscribe({
      snapshot() {
        emitLog("info", "Subscribed to ringly.events");
      },
      update(msg: { type?: string; payload?: { event?: Record<string, unknown> } }) {
        if (msg?.type === "plugin.rpc.closed") {
          eventSub = null;
          emitLog("warn", "ringly.events closed (plugin reloaded) — resubscribing");
          scheduleResubscribe(c);
          return;
        }
        if (msg?.type !== "plugin.rpc.event") return;
        const ev = msg.payload?.event;
        if (!ev || typeof ev !== "object") return;
        if (ev.type === "ptt_completed") {
          try {
            window.AndroidBridge?.onPttCompleted(JSON.stringify(ev));
          } catch (e) {
            emitLog("error", `onPttCompleted bridge error: ${String(e)}`);
          }
        } else if (ev.type === "ptt_transcribed") {
          emitLog("info", `Transcribed: ${String(ev.transcript ?? "")}`);
        } else if (ev.type === "settings_synced" && ev.settings) {
          try {
            window.AndroidBridge?.onRemoteSettingsSynced(
              JSON.stringify(ev.settings),
              String(ev.source ?? "paseo"),
            );
          } catch (e) {
            emitLog("error", `onRemoteSettingsSynced bridge error: ${String(e)}`);
          }
        } else if (ev.type === "ring_command" && typeof ev.command === "string") {
          try {
            window.AndroidBridge?.onRingCommand(ev.command);
          } catch (e) {
            emitLog("error", `onRingCommand bridge error: ${String(e)}`);
          }
        }
      },
      error(err: unknown) {
        eventSub = null;
        emitLog("warn", `ringly.events error: ${String(err)} — resubscribing`);
        scheduleResubscribe(c);
      },
    });
  } catch (err) {
    eventSub = null;
    emitLog("error", `Failed to subscribe ringly.events: ${String(err)}`);
    scheduleResubscribe(c);
  }
}

const bridgeApi = {
  async connect(rawTarget: string, clientId = "ringly-android", password = "") {
    await this.disconnect();
    currentTarget = rawTarget;
    let parsed: ParsedEndpoint;
    try {
      parsed = parseTarget(rawTarget, password);
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      emitState("error", msg);
      throw err;
    }

    emitState("connecting", parsed.label);
    emitLog("info", `Connecting to ${parsed.label}`);

    const c = new DaemonClient({
      url: parsed.wsUrl,
      clientId,
      password: parsed.password,
      e2ee: parsed.e2ee,
      reconnect: { enabled: true, baseDelayMs: 1000, maxDelayMs: 15000 },
    } as ConstructorParameters<typeof DaemonClient>[0]);

    c.subscribeConnectionStatus((state: { status: string; reason?: string }) => {
      emitState(state.status, state.reason ?? parsed.label);
      if (state.status === "connected") {
        attachEvents(c);
        void this.listModels();
      }
    });

    client = c;
    try {
      await c.connect();
      emitState("connected", parsed.label);
      attachEvents(c);
      void this.listModels();
      emitLog("info", `Connected (${parsed.label})`);
      return true;
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      emitState("error", msg);
      emitLog("error", `Connect failed: ${msg}`);
      return false;
    }
  },

  async disconnect() {
    if (resubTimer) {
      clearTimeout(resubTimer);
      resubTimer = null;
    }
    if (eventSub) {
      try {
        await eventSub.release?.();
      } catch {
        // ignore
      }
      eventSub = null;
    }
    if (client) {
      try {
        await client.close();
      } catch {
        // ignore
      }
      client = null;
    }
    emitState("disconnected", "");
  },

  async submitPtt(
    audioBase64: string,
    format: "pcm16" | "wav" | "m4a" | "mp4" | "webm",
    sampleRate: number,
    source: "ring_mic" | "phone_mic" | "paseo_ui" | "cli_test",
    textOverride = "",
    skipTts = false,
    modelOverride = "",
    thinkingOverride = "",
    language = "",
    accountOverride = "",
  ) {
    if (!client) {
      window.AndroidBridge?.onPttStarted("", "", "error", "Not connected to Paseo Relay");
      return;
    }
    try {
      const res = (await client.invokePluginRpc("ringly", "ringly.ptt.start", {
        audioBase64: audioBase64 || undefined,
        format,
        sampleRate,
        source,
        textOverride: textOverride || undefined,
        skipTts: Boolean(skipTts),
        modelOverride: modelOverride || undefined,
        accountOverride: accountOverride || undefined,
        thinkingOverride: thinkingOverride || undefined,
        language: language || undefined,
      })) as { turnId: string; transcript: string; status: string; error?: string };

      window.AndroidBridge?.onPttStarted(
        res.turnId ?? "",
        res.transcript ?? "",
        res.status ?? "error",
        res.error ?? "",
      );

      // Fallback poll in case a reconnect dropped the live ptt_completed push.
      if (res.status === "pending" && res.turnId) {
        this.pollTurnFallback(res.turnId);
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      emitLog("error", `submitPtt failed: ${msg}`);
      window.AndroidBridge?.onPttStarted("", "", "error", msg);
    }
  },

  async listModels() {
    if (!client) return;
    try {
      const res = await client.invokePluginRpc("ringly", "ringly.providers.list", {});
      window.AndroidBridge?.onPaseoModels(JSON.stringify(res));
    } catch (err) {
      emitLog("warn", `listModels failed: ${String(err)}`);
    }
  },

  async importSkillsFromPaseo() {
    if (!client) return;
    try {
      const res = await client.invokePluginRpc("ringly", "ringly.skillsly.export", {});
      window.AndroidBridge?.onSkillsImportedFromPaseo(JSON.stringify(res));
    } catch (err) {
      emitLog("warn", `importSkillsFromPaseo failed: ${String(err)}`);
    }
  },

  async importMcpsFromPaseo() {
    if (!client) return;
    try {
      const res = await client.invokePluginRpc("ringly", "ringly.mcpsly.export", {});
      window.AndroidBridge?.onMcpsImportedFromPaseo(JSON.stringify(res));
    } catch (err) {
      emitLog("warn", `importMcpsFromPaseo failed: ${String(err)}`);
    }
  },

  async pullSettings() {
    if (!client) return;
    try {
      const res = (await client.invokePluginRpc("ringly", "ringly.settings.get", {})) as {
        settings?: Record<string, unknown>;
      };
      if (res?.settings) {
        window.AndroidBridge?.onRemoteSettingsSynced(JSON.stringify(res.settings), "paseo_init");
      }
    } catch (err) {
      emitLog("warn", `pullSettings failed: ${String(err)}`);
    }
  },

  async pushSettings(patchJson: string, updatedAt: number, force = false) {
    if (!client) return;
    try {
      const patch = JSON.parse(patchJson);
      await client.invokePluginRpc("ringly", "ringly.settings.update", {
        patch,
        source: "android",
        updatedAt,
        force: Boolean(force),
      });
    } catch (err) {
      emitLog("warn", `pushSettings failed: ${String(err)}`);
    }
  },

  pollTurnFallback(turnId: string) {
    let attempts = 0;
    const timer = setInterval(async () => {
      attempts += 1;
      if (attempts > 35 || !client) {
        clearInterval(timer);
        return;
      }
      if (attempts < 4) return; // Give live event subscription 8s first.
      try {
        const res = (await client.invokePluginRpc("ringly", "ringly.ptt.get_turn", { turnId })) as
          | {
              status: string;
              turnId: string;
              transcript: string;
              replyText: string;
              spokenText: string;
              detectedLanguage?: string;
              audioBase64: string;
              mimeType: string;
              durationMs: number;
              agentId: string;
              error?: string;
              timings: { sttMs: number; agentMs: number; ttsMs: number; totalMs: number };
            }
          | null;
        if (res && res.status !== "pending") {
          clearInterval(timer);
          window.AndroidBridge?.onPttCompleted(
            JSON.stringify({
              type: "ptt_completed",
              turn: {
                turnId: res.turnId,
                createdAt: Date.now(),
                source: "ring_mic",
                transcript: res.transcript,
                replyText: res.replyText,
                spokenText: res.spokenText,
                agentId: res.agentId,
                status: res.status,
                error: res.error,
                timings: res.timings,
              },
              detectedLanguage: res.detectedLanguage,
              audioBase64: res.audioBase64,
              mimeType: res.mimeType,
              durationMs: res.durationMs,
            }),
          );
        }
      } catch {
        // retry on next tick
      }
    }, 2500);
  },

  async syncHealth(payloadJson: string) {
    if (!client) return;
    try {
      const payload = JSON.parse(payloadJson);
      const res = await client.invokePluginRpc("ringly", "ringly.health.sync", payload);
      window.AndroidBridge?.onHealthSynced(JSON.stringify(res));
    } catch (err) {
      emitLog("error", `syncHealth failed: ${String(err)}`);
    }
  },

  getState() {
    return JSON.stringify({ state: currentState, hasTarget: Boolean(currentTarget) });
  },
};

window.RinglyBridge = bridgeApi;
emitLog("info", "Ringly Paseo Relay bridge loaded");
