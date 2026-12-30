import { DaemonClient } from "@getpaseo/client/internal/daemon-client";
import { parseConnectionOfferFromUrl } from "@getpaseo/protocol/connection-offer";
import { buildRelayWebSocketUrl, parseRelayConnectionUri } from "@getpaseo/protocol/daemon-endpoints";

declare global {
  interface Window {
    AndroidBridge?: {
      onConnectionState(
        hostId: string,
        state: string,
        detail: string,
        serverHostname: string,
        serverId: string,
      ): void;
      onPttStarted(hostId: string, turnId: string, transcript: string, status: string, error: string): void;
      onPttCompleted(hostId: string, payloadJson: string): void;
      onHealthSynced(hostId: string, payloadJson: string): void;
      onPaseoModels(hostId: string, payloadJson: string): void;
      onRemoteSettingsSynced(hostId: string, payloadJson: string, source: string): void;
      onRingCommand(hostId: string, command: string): void;
      onLog(hostId: string, level: string, message: string): void;
    };
    RinglyBridge: typeof bridgeApi;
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

interface HostConn {
  hostId: string;
  client: DaemonClient;
  label: string;
  target: string;
  state: string;
  eventSub: { release?: () => Promise<void> } | null;
  resubTimer: ReturnType<typeof setTimeout> | null;
  modelsRetryTimer: ReturnType<typeof setTimeout> | null;
  closed: boolean;
}

const connections = new Map<string, HostConn>();

function emitLog(hostId: string, level: string, message: string) {
  try {
    window.AndroidBridge?.onLog(hostId, level, message);
  } catch {
    // ignore outside Android
  }
}

function readServerMeta(c: DaemonClient | null): { hostname: string; serverId: string } {
  if (!c) return { hostname: "", serverId: "" };
  try {
    const info = (c as unknown as {
      getLastServerInfoMessage?: () => { hostname?: string; serverId?: string } | null;
    }).getLastServerInfoMessage?.();
    return {
      hostname: typeof info?.hostname === "string" ? info.hostname.trim() : "",
      serverId: typeof info?.serverId === "string" ? info.serverId.trim() : "",
    };
  } catch {
    return { hostname: "", serverId: "" };
  }
}

function emitState(hostId: string, state: string, detail = "", c: DaemonClient | null = null) {
  const conn = connections.get(hostId);
  if (conn) conn.state = state;
  const meta = state === "connected" ? readServerMeta(c ?? conn?.client ?? null) : { hostname: "", serverId: "" };
  try {
    window.AndroidBridge?.onConnectionState(hostId, state, detail, meta.hostname, meta.serverId);
  } catch {
    // ignore outside Android
  }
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

  // 3. Direct ws:// or wss:// endpoint (Loopback / LAN / adb reverse / Tailscale)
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

function scheduleResubscribe(conn: HostConn) {
  if (conn.closed || conn.resubTimer || connections.get(conn.hostId) !== conn) return;
  conn.resubTimer = setTimeout(() => {
    conn.resubTimer = null;
    if (!conn.closed && connections.get(conn.hostId) === conn && !conn.eventSub) {
      attachEvents(conn);
    }
  }, 1500);
}

function attachEvents(conn: HostConn) {
  if (conn.closed || conn.eventSub || connections.get(conn.hostId) !== conn) return;
  try {
    const sub = conn.client.observePluginRpc("ringly", "ringly.events", {});
    conn.eventSub = sub;
    sub.subscribe({
      snapshot() {
        emitLog(conn.hostId, "info", "Subscribed to ringly.events");
      },
      update(msg: { type?: string; payload?: { event?: Record<string, unknown> } }) {
        if (conn.closed || connections.get(conn.hostId) !== conn) return;
        if (msg?.type === "plugin.rpc.closed") {
          conn.eventSub = null;
          emitLog(conn.hostId, "warn", "ringly.events closed (plugin reloaded) — resubscribing");
          scheduleResubscribe(conn);
          return;
        }
        if (msg?.type !== "plugin.rpc.event") return;
        const ev = msg.payload?.event;
        if (!ev || typeof ev !== "object") return;
        if (ev.type === "ptt_completed") {
          try {
            window.AndroidBridge?.onPttCompleted(conn.hostId, JSON.stringify(ev));
          } catch (e) {
            emitLog(conn.hostId, "error", `onPttCompleted bridge error: ${String(e)}`);
          }
        } else if (ev.type === "ptt_transcribed") {
          emitLog(conn.hostId, "info", `Transcribed: ${String(ev.transcript ?? "")}`);
        } else if (ev.type === "settings_synced" && ev.settings) {
          try {
            window.AndroidBridge?.onRemoteSettingsSynced(
              conn.hostId,
              JSON.stringify(ev.settings),
              String(ev.source ?? "paseo"),
            );
          } catch (e) {
            emitLog(conn.hostId, "error", `onRemoteSettingsSynced bridge error: ${String(e)}`);
          }
        } else if (ev.type === "ring_command" && typeof ev.command === "string") {
          try {
            window.AndroidBridge?.onRingCommand(conn.hostId, ev.command);
          } catch (e) {
            emitLog(conn.hostId, "error", `onRingCommand bridge error: ${String(e)}`);
          }
        }
      },
      error(err: unknown) {
        conn.eventSub = null;
        emitLog(conn.hostId, "warn", `ringly.events error: ${String(err)} — resubscribing`);
        scheduleResubscribe(conn);
      },
    });
  } catch (err) {
    conn.eventSub = null;
    emitLog(conn.hostId, "error", `Failed to subscribe ringly.events: ${String(err)}`);
    scheduleResubscribe(conn);
  }
}

async function listModelsWithRetry(conn: HostConn, attempt = 0) {
  if (conn.closed || connections.get(conn.hostId) !== conn) return;
  try {
    const res = await conn.client.invokePluginRpc("ringly", "ringly.providers.list", {});
    if (conn.closed || connections.get(conn.hostId) !== conn) return;
    window.AndroidBridge?.onPaseoModels(conn.hostId, JSON.stringify(res));
  } catch (err) {
    const msg = String(err);
    emitLog(conn.hostId, "warn", `listModels failed (attempt ${attempt + 1}): ${msg}`);
    // Local embedded daemon may still be compiling plugins right after port 6767 opens — retry cleanly.
    if (attempt < 6 && !conn.closed && connections.get(conn.hostId) === conn) {
      if (conn.modelsRetryTimer) clearTimeout(conn.modelsRetryTimer);
      conn.modelsRetryTimer = setTimeout(() => {
        conn.modelsRetryTimer = null;
        void listModelsWithRetry(conn, attempt + 1);
      }, 2500);
    }
  }
}

const bridgeApi = {
  async connect(hostId: string, rawTarget: string, clientId = "ringly-android", password = "") {
    await this.disconnect(hostId, false);
    let parsed: ParsedEndpoint;
    try {
      parsed = parseTarget(rawTarget, password);
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      emitState(hostId, "error", msg);
      throw err;
    }

    emitState(hostId, "connecting", parsed.label);
    emitLog(hostId, "info", `Connecting to ${parsed.label}`);

    const c = new DaemonClient({
      url: parsed.wsUrl,
      clientId,
      password: parsed.password,
      e2ee: parsed.e2ee,
      reconnect: { enabled: true, baseDelayMs: 1000, maxDelayMs: 15000 },
    } as ConstructorParameters<typeof DaemonClient>[0]);

    const conn: HostConn = {
      hostId,
      client: c,
      label: parsed.label,
      target: rawTarget,
      state: "connecting",
      eventSub: null,
      resubTimer: null,
      modelsRetryTimer: null,
      closed: false,
    };
    connections.set(hostId, conn);

    c.subscribeConnectionStatus((state: { status: string; reason?: string }) => {
      if (conn.closed || connections.get(hostId) !== conn) return;
      emitState(hostId, state.status, state.reason ?? parsed.label, c);
      if (state.status === "connected") {
        attachEvents(conn);
        void listModelsWithRetry(conn, 0);
      }
    });

    try {
      await c.connect();
      if (conn.closed || connections.get(hostId) !== conn) return false;
      emitState(hostId, "connected", parsed.label, c);
      attachEvents(conn);
      void listModelsWithRetry(conn, 0);
      const meta = readServerMeta(c);
      emitLog(hostId, "info", `Connected (${parsed.label}, hostname=${meta.hostname || "?"})`);
      return true;
    } catch (err) {
      if (conn.closed || connections.get(hostId) !== conn) return false;
      const msg = err instanceof Error ? err.message : String(err);
      emitState(hostId, "error", msg, c);
      emitLog(hostId, "error", `Connect failed: ${msg}`);
      return false;
    }
  },

  async disconnect(hostId: string, notify = true) {
    const conn = connections.get(hostId);
    if (conn) {
      conn.closed = true;
      connections.delete(hostId);
      if (conn.resubTimer) {
        clearTimeout(conn.resubTimer);
        conn.resubTimer = null;
      }
      if (conn.modelsRetryTimer) {
        clearTimeout(conn.modelsRetryTimer);
        conn.modelsRetryTimer = null;
      }
      if (conn.eventSub) {
        try {
          await conn.eventSub.release?.();
        } catch {
          // ignore
        }
        conn.eventSub = null;
      }
      try {
        await conn.client.close();
      } catch {
        // ignore
      }
    }
    if (notify) {
      emitState(hostId, "disconnected", "");
    }
  },

  async disconnectAll() {
    const ids = Array.from(connections.keys());
    for (const id of ids) {
      await this.disconnect(id, true);
    }
  },

  async submitPtt(
    hostId: string,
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
    modeOverride = "",
  ) {
    const conn = connections.get(hostId);
    if (!conn || conn.closed) {
      window.AndroidBridge?.onPttStarted(hostId, "", "", "error", "Selected Paseo host is not connected");
      return;
    }
    try {
      const res = (await conn.client.invokePluginRpc("ringly", "ringly.ptt.start", {
        audioBase64: audioBase64 || undefined,
        format,
        sampleRate,
        source,
        textOverride: textOverride || undefined,
        skipTts: Boolean(skipTts),
        modelOverride: modelOverride || undefined,
        accountOverride: accountOverride || undefined,
        thinkingOverride: thinkingOverride || undefined,
        modeOverride: modeOverride || undefined,
        language: language || undefined,
      })) as { turnId: string; transcript: string; status: string; error?: string };

      window.AndroidBridge?.onPttStarted(
        hostId,
        res.turnId ?? "",
        res.transcript ?? "",
        res.status ?? "error",
        res.error ?? "",
      );

      // Fallback poll in case a reconnect dropped the live ptt_completed push.
      if (res.status === "pending" && res.turnId) {
        this.pollTurnFallback(conn, res.turnId);
      }
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      emitLog(hostId, "error", `submitPtt failed: ${msg}`);
      window.AndroidBridge?.onPttStarted(hostId, "", "", "error", msg);
    }
  },

  async listModels(hostId: string) {
    const conn = connections.get(hostId);
    if (!conn || conn.closed) return;
    await listModelsWithRetry(conn, 0);
  },

  async pullSettings(hostId: string) {
    const conn = connections.get(hostId);
    if (!conn || conn.closed) return;
    try {
      const res = (await conn.client.invokePluginRpc("ringly", "ringly.settings.get", {})) as {
        settings?: Record<string, unknown>;
      };
      if (res?.settings) {
        window.AndroidBridge?.onRemoteSettingsSynced(hostId, JSON.stringify(res.settings), "paseo_init");
      }
    } catch (err) {
      emitLog(hostId, "warn", `pullSettings failed: ${String(err)}`);
    }
  },

  async pushSettings(hostId: string, patchJson: string, updatedAt: number, force = false) {
    const conn = connections.get(hostId);
    if (!conn || conn.closed) return;
    try {
      const patch = JSON.parse(patchJson);
      await conn.client.invokePluginRpc("ringly", "ringly.settings.update", {
        patch,
        source: "android",
        updatedAt,
        force: Boolean(force),
      });
    } catch (err) {
      emitLog(hostId, "warn", `pushSettings failed: ${String(err)}`);
    }
  },

  pollTurnFallback(conn: HostConn, turnId: string) {
    let attempts = 0;
    const timer = setInterval(async () => {
      attempts += 1;
      if (attempts > 35 || conn.closed || connections.get(conn.hostId) !== conn) {
        clearInterval(timer);
        return;
      }
      if (attempts < 4) return; // Give live event subscription 8s first.
      try {
        const res = (await conn.client.invokePluginRpc("ringly", "ringly.ptt.get_turn", { turnId })) as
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
            conn.hostId,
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

  async syncHealth(hostId: string, payloadJson: string) {
    const conn = connections.get(hostId);
    if (!conn || conn.closed) return;
    try {
      const payload = JSON.parse(payloadJson);
      const res = await conn.client.invokePluginRpc("ringly", "ringly.health.sync", payload);
      window.AndroidBridge?.onHealthSynced(hostId, JSON.stringify(res));
    } catch (err) {
      emitLog(hostId, "error", `syncHealth failed: ${String(err)}`);
    }
  },

  getState() {
    const out: Record<string, { state: string; hasTarget: boolean }> = {};
    for (const [id, conn] of connections.entries()) {
      out[id] = { state: conn.state, hasTarget: Boolean(conn.target) };
    }
    return JSON.stringify(out);
  },
};

window.RinglyBridge = bridgeApi;
emitLog("bridge", "info", "Ringly multi-host Paseo bridge loaded");
