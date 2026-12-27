/// <reference types="node" />
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  DEFAULT_SYNCED_SETTINGS,
  syncedSettingsSchema,
  type HealthSummary,
  type PttTurnRecord,
  type RingDeviceInfo,
  type SyncedSettings,
} from "../shared/contracts";

interface HeartRateSample {
  timestamp: number;
  bpm: number;
  min?: number;
  max?: number;
  manual?: boolean;
}

interface Spo2Sample {
  timestamp: number;
  percent: number;
  min?: number;
  max?: number;
  manual?: boolean;
}

interface CombinedVitalSample {
  timestamp: number;
  hrAvg?: number;
  hrMin?: number;
  hrMax?: number;
  spo2?: number;
  manual?: boolean;
}

interface StepDay {
  date: string;
  steps: number;
  distanceMeters?: number;
  calories?: number;
}

interface SleepDay {
  date: string;
  totalMinutes: number;
  deepMinutes?: number;
  lightMinutes?: number;
  remMinutes?: number;
  awakeMinutes?: number;
  segments?: Array<{
    start: number;
    end: number;
    stage: "awake" | "light" | "deep" | "rem" | "unknown";
  }>;
}

interface PersistedState {
  orchestratorAgentId: string | null;
  orchestratorWorkspaceId: string | null;
  orchestratorLastActiveAt: number;
  device: RingDeviceInfo | null;
  lastSyncedAt: number | null;
  syncedSettings: SyncedSettings;
  heartRate: HeartRateSample[];
  spo2: Spo2Sample[];
  steps: StepDay[];
  sleep: SleepDay[];
  recentTurns: PttTurnRecord[];
}

const MAX_SAMPLES = 2000;
const MAX_DAYS = 90;
const MAX_TURNS = 40;

function paseoHome(): string {
  const configured = process.env.PASEO_HOME?.trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), ".paseo");
}

function stateFilePath(): string {
  return path.join(paseoHome(), "plugin-data", "ringly", "state.json");
}

function emptyState(): PersistedState {
  return {
    orchestratorAgentId: null,
    orchestratorWorkspaceId: null,
    orchestratorLastActiveAt: 0,
    device: null,
    lastSyncedAt: null,
    syncedSettings: { ...DEFAULT_SYNCED_SETTINGS },
    heartRate: [],
    spo2: [],
    steps: [],
    sleep: [],
    recentTurns: [],
  };
}

let cached: PersistedState | null = null;
let orchestratorTurnInFlight = false;

function loadState(): PersistedState {
  if (cached) return cached;
  const file = stateFilePath();
  try {
    const parsed = JSON.parse(fs.readFileSync(file, "utf8")) as Partial<PersistedState>;
    const rawSettings = parsed.syncedSettings ?? {};
    const unifiedVitalsInterval =
      typeof (rawSettings as Partial<SyncedSettings>).vitalsIntervalMin === "number"
        ? (rawSettings as Partial<SyncedSettings>).vitalsIntervalMin!
        : typeof (rawSettings as Partial<SyncedSettings>).hrIntervalMin === "number"
          ? (rawSettings as Partial<SyncedSettings>).hrIntervalMin!
          : DEFAULT_SYNCED_SETTINGS.vitalsIntervalMin;
    const rawObj = rawSettings as Record<string, unknown>;
    const rawPrio = Array.isArray(rawObj.platformPriority) ? rawObj.platformPriority : null;
    const migratedPrio = rawPrio
      ? Array.from(
          new Set(
            rawPrio
              .map((p) => {
                const s = String(p ?? "").trim();
                if (s === "paseo") return "paseo";
                if (
                  s === "gemini_assistant" ||
                  s === "phone_assistant" ||
                  s === "assistant_audio" ||
                  s === "gemini_api"
                ) {
                  return "gemini_assistant";
                }
                return "";
              })
              .filter(Boolean),
          ),
        )
      : undefined;
    const migratedGemEnabled =
      typeof rawObj.geminiAssistantEnabled === "boolean"
        ? rawObj.geminiAssistantEnabled
        : typeof rawObj.phoneAssistantEnabled === "boolean" || typeof rawObj.geminiApiEnabled === "boolean"
          ? Boolean(rawObj.phoneAssistantEnabled || rawObj.geminiApiEnabled)
          : DEFAULT_SYNCED_SETTINGS.geminiAssistantEnabled;
    const normalizedSettings = syncedSettingsSchema.parse({
      ...rawSettings,
      geminiAssistantEnabled: migratedGemEnabled,
      ...(migratedPrio && migratedPrio.length ? { platformPriority: migratedPrio } : {}),
      vitalsIntervalMin: unifiedVitalsInterval,
      hrIntervalMin: unifiedVitalsInterval,
      spo2IntervalMin: unifiedVitalsInterval,
    });
    cached = {
      ...emptyState(),
      ...parsed,
      syncedSettings: normalizedSettings,
      recentTurns: [],
    };
  } catch {
    cached = emptyState();
  }
  return cached;
}

function saveState(state: PersistedState): void {
  cached = state;
  const file = stateFilePath();
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const tmp = `${file}.tmp.${process.pid}`;
  fs.writeFileSync(tmp, JSON.stringify(state, null, 2), "utf8");
  fs.renameSync(tmp, file);
}

function mergeByTimestamp<T extends { timestamp: number }>(existing: T[], incoming: T[]): T[] {
  const byTs = new Map<number, T>();
  for (const item of existing) byTs.set(item.timestamp, item);
  for (const item of incoming) byTs.set(item.timestamp, item);
  return Array.from(byTs.values())
    .sort((a, b) => a.timestamp - b.timestamp)
    .slice(-MAX_SAMPLES);
}

function mergeByDate<T extends { date: string }>(existing: T[], incoming: T[]): T[] {
  const byDate = new Map<string, T>();
  for (const item of existing) byDate.set(item.date, item);
  for (const item of incoming) byDate.set(item.date, item);
  return Array.from(byDate.values())
    .sort((a, b) => a.date.localeCompare(b.date))
    .slice(-MAX_DAYS);
}

export function getSavedOrchestratorAgentId(): string | null {
  return loadState().orchestratorAgentId;
}

export function setSavedOrchestratorAgentId(agentId: string | null): void {
  const state = loadState();
  state.orchestratorAgentId = agentId;
  saveState(state);
}

export function getSavedOrchestratorWorkspaceId(): string | null {
  return loadState().orchestratorWorkspaceId;
}

export function setSavedOrchestratorSession(agentId: string | null, workspaceId: string | null): void {
  const state = loadState();
  state.orchestratorAgentId = agentId;
  state.orchestratorWorkspaceId = workspaceId;
  // Do NOT start the idle countdown when a session is first created; start strictly after the agent finishes its reply.
  state.orchestratorLastActiveAt = 0;
  if (!agentId) orchestratorTurnInFlight = false;
  saveState(state);
}

export function getOrchestratorLastActiveAt(): number {
  return loadState().orchestratorLastActiveAt || 0;
}

export function isOrchestratorTurnInFlight(): boolean {
  return orchestratorTurnInFlight;
}

export function markOrchestratorTurnStarted(agentId?: string): void {
  const state = loadState();
  if (agentId && state.orchestratorAgentId && state.orchestratorAgentId !== agentId) return;
  orchestratorTurnInFlight = true;
}

/** Stamps the idle timer strictly when the agent has finished its last message. */
export function markOrchestratorTurnFinished(agentId?: string): void {
  const state = loadState();
  if (agentId && state.orchestratorAgentId && state.orchestratorAgentId !== agentId) return;
  if (!state.orchestratorAgentId && agentId) {
    state.orchestratorAgentId = agentId;
  }
  orchestratorTurnInFlight = false;
  state.orchestratorLastActiveAt = Date.now();
  saveState(state);
}

export function appendTurnRecord(_turn: PttTurnRecord): void {
  // Intentionally do not store conversation history per user request.
}

export function getRecentTurns(_limit = 20): PttTurnRecord[] {
  return [];
}

export function getSyncedSettings(): SyncedSettings {
  return { ...loadState().syncedSettings };
}

export function updateSyncedSettings(
  patch: Partial<SyncedSettings>,
  updatedAt?: number,
  _force = false,
): SyncedSettings {
  const state = loadState();
  const current = state.syncedSettings;
  const normalizedPatch = { ...patch };
  const patchedVitalsInterval =
    normalizedPatch.vitalsIntervalMin ??
    normalizedPatch.hrIntervalMin ??
    normalizedPatch.spo2IntervalMin;
  if (patchedVitalsInterval !== undefined) {
    normalizedPatch.vitalsIntervalMin = patchedVitalsInterval;
    normalizedPatch.hrIntervalMin = patchedVitalsInterval;
    normalizedPatch.spo2IntervalMin = patchedVitalsInterval;
  }
  // Never drop live 2-way edits on phone/Mac wall-clock skew; Ringly Android pushes full state on reconnect.
  const nextTs = Math.max(Date.now(), updatedAt ?? 0, current.updatedAt + 1);
  const merged = syncedSettingsSchema.parse({
    ...current,
    ...normalizedPatch,
    updatedAt: nextTs,
  });
  state.syncedSettings = merged;
  saveState(state);
  return { ...merged };
}

export function syncHealthBatch(input: {
  device?: RingDeviceInfo;
  heartRate?: HeartRateSample[];
  spo2?: Spo2Sample[];
  steps?: StepDay[];
  sleep?: SleepDay[];
}): {
  syncedAt: number;
  counts: { heartRate: number; spo2: number; steps: number; sleep: number };
} {
  const state = loadState();
  const now = Date.now();
  if (input.device) {
    const mergedDevice: RingDeviceInfo = {
      ...(state.device ?? {}),
      ...input.device,
      lastSeenAt: input.device.lastSeenAt ?? now,
    };
    if (mergedDevice.connected === false) {
      delete mergedDevice.battery;
      mergedDevice.charging = false;
    }
    state.device = mergedDevice;
  }
  if (input.heartRate?.length) {
    state.heartRate = mergeByTimestamp(state.heartRate, input.heartRate);
  }
  if (input.spo2?.length) {
    state.spo2 = mergeByTimestamp(state.spo2, input.spo2);
  }
  if (input.steps?.length) {
    state.steps = mergeByDate(state.steps, input.steps);
  }
  if (input.sleep?.length) {
    state.sleep = mergeByDate(state.sleep, input.sleep);
  }
  state.lastSyncedAt = now;
  saveState(state);

  return {
    syncedAt: now,
    counts: {
      heartRate: input.heartRate?.length ?? 0,
      spo2: input.spo2?.length ?? 0,
      steps: input.steps?.length ?? 0,
      sleep: input.sleep?.length ?? 0,
    },
  };
}

function coalesceHr(samples: HeartRateSample[], windowMs = 90_000): HeartRateSample[] {
  if (!samples.length) return [];
  const sorted = [...samples].sort((a, b) => a.timestamp - b.timestamp);
  const out: HeartRateSample[] = [];
  let grp: HeartRateSample[] = [];
  const flush = () => {
    if (!grp.length) return;
    const latest = grp[grp.length - 1]!;
    const min = Math.min(...grp.map((g) => g.min ?? g.bpm));
    const max = Math.max(...grp.map((g) => g.max ?? g.bpm));
    const avg = Math.round(grp.reduce((acc, g) => acc + g.bpm, 0) / grp.length);
    const manual = grp.some((g) => Boolean(g.manual)) || grp.length >= 2;
    out.push({ timestamp: latest.timestamp, bpm: avg, min, max, manual });
    grp = [];
  };
  for (const pt of sorted) {
    if (!grp.length) {
      grp.push(pt);
    } else {
      const prev = grp[grp.length - 1]!;
      const sameBurst = pt.timestamp - prev.timestamp <= windowMs && !(pt.manual && prev.manual);
      if (sameBurst) grp.push(pt);
      else {
        flush();
        grp.push(pt);
      }
    }
  }
  flush();
  return out;
}

function coalesceSpo2(samples: Spo2Sample[], windowMs = 90_000): Spo2Sample[] {
  if (!samples.length) return [];
  const sorted = [...samples].sort((a, b) => a.timestamp - b.timestamp);
  const out: Spo2Sample[] = [];
  let grp: Spo2Sample[] = [];
  const flush = () => {
    if (!grp.length) return;
    const latest = grp[grp.length - 1]!;
    const min = Math.min(...grp.map((g) => g.min ?? g.percent));
    const max = Math.max(...grp.map((g) => g.max ?? g.percent));
    const avg = Math.round(grp.reduce((acc, g) => acc + g.percent, 0) / grp.length);
    const manual = grp.some((g) => Boolean(g.manual)) || grp.length >= 2;
    out.push({ timestamp: latest.timestamp, percent: avg, min, max, manual });
    grp = [];
  };
  for (const pt of sorted) {
    if (!grp.length) {
      grp.push(pt);
    } else {
      const prev = grp[grp.length - 1]!;
      const sameBurst = pt.timestamp - prev.timestamp <= windowMs && !(pt.manual && prev.manual);
      if (sameBurst) grp.push(pt);
      else {
        flush();
        grp.push(pt);
      }
    }
  }
  flush();
  return out;
}

function combineVitalSeries(
  hrList: HeartRateSample[],
  spo2List: Spo2Sample[],
  pairWindowMs = 120_000,
): CombinedVitalSample[] {
  const usedSpo2 = new Array<boolean>(spo2List.length).fill(false);
  const out: CombinedVitalSample[] = [];
  for (const hr of hrList) {
    let bestIdx = -1;
    let bestDelta = Number.MAX_SAFE_INTEGER;
    for (let i = 0; i < spo2List.length; i++) {
      if (usedSpo2[i]) continue;
      const delta = Math.abs(spo2List[i]!.timestamp - hr.timestamp);
      if (delta <= pairWindowMs && delta < bestDelta) {
        bestDelta = delta;
        bestIdx = i;
      }
    }
    if (bestIdx >= 0) {
      usedSpo2[bestIdx] = true;
      const sp = spo2List[bestIdx]!;
      out.push({
        timestamp: Math.max(hr.timestamp, sp.timestamp),
        hrAvg: Math.round(hr.bpm),
        hrMin: Math.round(hr.min ?? hr.bpm),
        hrMax: Math.round(hr.max ?? hr.bpm),
        spo2: Math.round(sp.percent),
        manual: Boolean(hr.manual || sp.manual),
      });
    } else {
      out.push({
        timestamp: hr.timestamp,
        hrAvg: Math.round(hr.bpm),
        hrMin: Math.round(hr.min ?? hr.bpm),
        hrMax: Math.round(hr.max ?? hr.bpm),
        manual: Boolean(hr.manual),
      });
    }
  }
  for (let i = 0; i < spo2List.length; i++) {
    if (!usedSpo2[i]) {
      const sp = spo2List[i]!;
      out.push({
        timestamp: sp.timestamp,
        spo2: Math.round(sp.percent),
        manual: Boolean(sp.manual),
      });
    }
  }
  return out.sort((a, b) => a.timestamp - b.timestamp);
}

export function getHealthSummary(days = 7): HealthSummary {
  const state = loadState();
  const todayKey = new Date().toISOString().slice(0, 10);
  const coalescedHr = coalesceHr(state.heartRate);
  const coalescedSp = coalesceSpo2(state.spo2);
  const combinedVitals = combineVitalSeries(coalescedHr, coalescedSp);
  const latestHeartRate = coalescedHr.length ? coalescedHr[coalescedHr.length - 1]! : null;
  const latestSpo2 = coalescedSp.length ? coalescedSp[coalescedSp.length - 1]! : null;
  const latestVitals = combinedVitals.length ? combinedVitals[combinedVitals.length - 1]! : null;
  const todaySteps =
    state.steps.find((item) => item.date === todayKey) ??
    (state.steps.length ? state.steps[state.steps.length - 1]! : null);
  const latestSleep = state.sleep.length ? state.sleep[state.sleep.length - 1]! : null;

  return {
    device: state.device,
    lastSyncedAt: state.lastSyncedAt,
    latestHeartRate,
    latestSpo2,
    latestVitals,
    todaySteps,
    latestSleep,
    recentHeartRate: coalescedHr.slice(-120),
    recentSpo2: coalescedSp.slice(-120),
    recentVitals: combinedVitals.slice(-120),
    dailySteps: state.steps.slice(-days),
    dailySleep: state.sleep.slice(-days),
  };
}
