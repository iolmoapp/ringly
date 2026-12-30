import type { PaseoApi } from "@getpaseo/client";
import { defineAgentTool, type PluginServerContext } from "@getpaseo/plugin/server";
import { z } from "zod";
import {
  DEFAULT_RINGLY_CONFIG,
  pttGetTurnRpc,
  pttStartRpc,
  pttTurnRpc,
  ringlyCommandRpc,
  ringlyEventsSub,
  ringlyHealthSummaryRpc,
  ringlyHealthSyncRpc,
  ringlyProvidersListRpc,
  ringlySettings,
  ringlySettingsGetRpc,
  ringlySettingsUpdateRpc,
  ringlyStatusRpc,
  ringlySynthesizeRpc,
  type RinglyConfig,
  type RinglyEvent,
} from "./shared/contracts";
import {
  RINGLY_ROLE_LABEL,
  RINGLY_ROLE_ORCHESTRATOR,
  archiveIdleOrchestratorIfExpired,
  disposeOrchestratorDaemonPool,
  listAvailableModels,
  resolveOrchestratorProvider,
} from "./server/orchestrator";
import { getCachedTurn, handlePttTurn, startAsyncPttTurn } from "./server/ptt";
import {
  checkSpeechStatus,
  disposeSpeechEngines,
  listLocalSttModels,
  synthesizeSpeech,
} from "./server/speech";
import {
  getHealthSummary,
  getRecentTurns,
  getSavedOrchestratorAgentId,
  getSyncedSettings,
  markOrchestratorTurnFinished,
  markOrchestratorTurnStarted,
  syncHealthBatch,
  updateSyncedSettings,
} from "./server/store";

export default function contribute(server: PluginServerContext) {
  const settings = server.registerSettings(ringlySettings);
  const listeners = new Set<(event: RinglyEvent) => void>();

  const emit = (event: RinglyEvent) => {
    for (const listener of listeners) {
      try {
        listener(event);
      } catch {
        // Ignore individual subscriber failure.
      }
    }
  };

  async function readConfig(): Promise<RinglyConfig> {
    const state = await settings.read().catch(() => null);
    return state?.status === "ready" ? state.values : { ...DEFAULT_RINGLY_CONFIG };
  }

  const stopSettingsWatch = settings.subscribe((state) => {
    emit({ type: "settings_changed", revision: state.revision });
  });

  // Long-lived plugin-level Paseo API (Paseo >=0.23.0); falls back to handler context on 0.22.x.
  const servicePaseo: PaseoApi | null = (server as { paseo?: PaseoApi }).paseo ?? null;
  let fallbackPaseo: PaseoApi | null = null;
  const resolveBackgroundPaseo = (handlerPaseo?: PaseoApi): PaseoApi => {
    if (servicePaseo) return servicePaseo;
    if (handlerPaseo) {
      fallbackPaseo = handlerPaseo;
      return handlerPaseo;
    }
    if (!fallbackPaseo) throw new Error("Paseo API is not ready yet.");
    return fallbackPaseo;
  };

  // Periodic auto-archive countdown checker (uses long-lived server.paseo so caller-scoped contexts are never reused).
  const archiveTimer = setInterval(() => {
    const client = servicePaseo ?? fallbackPaseo;
    if (!client) return;
    void archiveIdleOrchestratorIfExpired(client).catch((err) => {
      console.error("[ringly] auto-archive check failed:", err);
    });
  }, 30_000);

  // Expose ring health telemetry directly to Ringly's voice orchestrator agent.
  const ringHealthTool = defineAgentTool({
    name: "ringly_get_health",
    title: "Read Smart Ring Health",
    description:
      "Read the user's latest smart ring battery, heart rate, SpO2, steps, and sleep summary synced from the Ringly Android app.",
    input: z.object({
      days: z.number().int().min(1).max(30).optional().describe("Number of recent days to include (default 7)."),
    }),
    execute({ days }) {
      const summary = getHealthSummary(days ?? 7);
      return {
        text: JSON.stringify(summary),
        structuredContent: summary,
      };
    },
  });

  server.addHook("agent.open.before", async ({ request }) => {
    const isRinglyOrchestrator = request.labels?.[RINGLY_ROLE_LABEL] === RINGLY_ROLE_ORCHESTRATOR;
    if (!isRinglyOrchestrator || !request.capabilities.tools) return;
    return {
      ...request,
      tools: [...(request.tools ?? []), ringHealthTool],
    };
  });

  // Pause idle countdown while a turn is running; start the countdown strictly after the agent finishes its last message.
  server.addHook("agent.turn.before", async ({ agent }, { paseo }) => {
    if (!servicePaseo) fallbackPaseo = paseo;
    if (agent.id === getSavedOrchestratorAgentId()) {
      markOrchestratorTurnStarted(agent.id);
    }
  });
  server.addHook("agent.turn.after", async ({ agent }, { paseo }) => {
    if (!servicePaseo) fallbackPaseo = paseo;
    if (agent.id === getSavedOrchestratorAgentId()) {
      markOrchestratorTurnFinished(agent.id);
    }
  });

  server.handle(ringlyEventsSub, (_input, { push, signal }) => {
    const listener = (event: RinglyEvent) => {
      if (signal.aborted) return;
      void push(event).catch(() => undefined);
    };
    listeners.add(listener);
    const cleanup = () => {
      listeners.delete(listener);
    };
    signal.addEventListener("abort", cleanup, { once: true });
    return cleanup;
  });

  server.handle(pttStartRpc, async (input, { paseo }) => {
    const config = await readConfig();
    // Background orchestrator runs after this RPC returns, so it must use long-lived server.paseo.
    return startAsyncPttTurn({ input, paseo: resolveBackgroundPaseo(paseo), config, emit });
  });

  server.handle(pttGetTurnRpc, async ({ turnId }) => {
    return getCachedTurn(turnId);
  });

  server.handle(pttTurnRpc, async (input, { paseo }) => {
    const config = await readConfig();
    return handlePttTurn({ input, paseo: resolveBackgroundPaseo(paseo), config, emit });
  });

  server.handle(ringlyHealthSyncRpc, async (input) => {
    const result = syncHealthBatch(input);
    emit({
      type: "health_synced",
      syncedAt: result.syncedAt,
      battery: input.device?.battery,
    });
    return { ok: true, ...result };
  });

  server.handle(ringlyHealthSummaryRpc, async ({ days }) => {
    return getHealthSummary(days ?? 7);
  });

  server.handle(ringlyStatusRpc, async (_input, { paseo }) => {
    if (!servicePaseo) fallbackPaseo = paseo;
    const config = await readConfig();
    const synced = getSyncedSettings();
    const effectiveConfig: RinglyConfig = {
      ...config,
      orchestratorProvider: synced.paseoModel !== "auto" ? synced.paseoModel : config.orchestratorProvider,
      orchestratorThinkingLevel:
        synced.paseoThinkingLevel !== "auto" ? synced.paseoThinkingLevel : config.orchestratorThinkingLevel,
      orchestratorPermissionMode: synced.paseoPermissionMode || config.orchestratorPermissionMode || "full_access",
    };
    const [{ stt, tts }, orchestratorProvider] = await Promise.all([
      checkSpeechStatus(config.sttModelOverride),
      resolveOrchestratorProvider(paseo, effectiveConfig),
    ]);
    const health = getHealthSummary(7);
    return {
      stt,
      tts,
      orchestratorAgentId: config.orchestratorAgentId.trim() || getSavedOrchestratorAgentId(),
      orchestratorProvider,
      device: health.device,
      health,
      syncedSettings: synced,
      recentTurns: getRecentTurns(0),
      availableSttModels: listLocalSttModels(),
    };
  });

  server.handle(ringlySettingsGetRpc, async () => {
    return { settings: getSyncedSettings() };
  });

  server.handle(ringlySettingsUpdateRpc, async ({ patch, source, updatedAt, force }) => {
    const next = updateSyncedSettings(patch, updatedAt, Boolean(force));
    emit({
      type: "settings_synced",
      settings: next,
      source: source ?? "paseo",
    });
    return { settings: next };
  });

  server.handle(ringlyCommandRpc, async ({ command }) => {
    emit({ type: "ring_command", command });
    return { ok: true };
  });

  server.handle(ringlyProvidersListRpc, async (_input, { paseo }) => {
    if (!servicePaseo) fallbackPaseo = paseo;
    const config = await readConfig();
    return listAvailableModels(paseo, config);
  });

  server.handle(ringlySynthesizeRpc, async ({ text, speed }) => {
    const config = await readConfig();
    return synthesizeSpeech({ text, speed: speed ?? config.ttsSpeed });
  });

  return () => {
    clearInterval(archiveTimer);
    stopSettingsWatch();
    listeners.clear();
    disposeSpeechEngines();
    disposeOrchestratorDaemonPool();
  };
}
