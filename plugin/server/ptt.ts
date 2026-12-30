/// <reference types="node" />
import crypto from "node:crypto";
import type { PaseoApi } from "@getpaseo/client";
import type { RpcInput, RpcOutput } from "@getpaseo/plugin";
import type {
  PttTurnRecord,
  RinglyConfig,
  RinglyEvent,
  pttStartRpc,
  pttTurnRpc,
} from "../shared/contracts";
import { detectSpokenLanguage, toSpokenText } from "../shared/text";
import { runOrchestratorTurn } from "./orchestrator";
import { synthesizeSpeech, transcribeAudio } from "./speech";
import { appendTurnRecord, getSyncedSettings } from "./store";

type PttTurnInput = RpcInput<typeof pttTurnRpc>;
type PttTurnOutput = RpcOutput<typeof pttTurnRpc>;
type PttStartOutput = RpcOutput<typeof pttStartRpc>;

let activeAgentQueue: Promise<unknown> = Promise.resolve();

// Keeps recent completed/in-flight turn results (including WAV audio) for 10 min for getTurn fetches.
const turnCache = new Map<string, { data: PttTurnOutput; expiresAt: number }>();
const TURN_CACHE_TTL_MS = 10 * 60_000;

function cacheTurn(data: PttTurnOutput): void {
  const now = Date.now();
  turnCache.set(data.turnId, { data, expiresAt: now + TURN_CACHE_TTL_MS });
  if (turnCache.size > 30) {
    for (const [k, v] of turnCache) {
      if (v.expiresAt < now) turnCache.delete(k);
    }
  }
}

export function getCachedTurn(turnId: string): PttTurnOutput | null {
  const hit = turnCache.get(turnId);
  if (!hit) return null;
  if (hit.expiresAt < Date.now()) {
    turnCache.delete(turnId);
    return null;
  }
  return hit.data;
}

async function runSttStep(input: PttTurnInput, config: RinglyConfig): Promise<{ transcript: string; sttMs: number }> {
  const override = input.textOverride?.trim() ?? "";
  if (override) return { transcript: override, sttMs: 0 };
  if (!input.audioBase64) return { transcript: "", sttMs: 0 };

  const start = Date.now();
  const synced = getSyncedSettings();
  const effectiveLang =
    input.language || (synced.voiceLanguage !== "auto" ? synced.voiceLanguage : "") || config.language || undefined;
  const transcript = await transcribeAudio({
    audioBase64: input.audioBase64,
    format: input.format ?? "pcm16",
    sampleRate: input.sampleRate ?? 16000,
    modelOverride: config.sttModelOverride,
    language: effectiveLang,
  });
  return { transcript, sttMs: Date.now() - start };
}

async function finishOrchestratorAndTts(params: {
  turnId: string;
  startedAt: number;
  source: "ring_mic" | "phone_mic" | "paseo_ui" | "cli_test";
  transcript: string;
  sttMs: number;
  input: PttTurnInput;
  paseo: PaseoApi;
  config: RinglyConfig;
  emit: (event: RinglyEvent) => void;
}): Promise<PttTurnOutput> {
  const { turnId, startedAt, source, transcript, sttMs, input, paseo, config, emit } = params;
  let agentMs = 0;
  let ttsMs = 0;

  try {
    const synced = getSyncedSettings();
    const effectiveModel = input.modelOverride?.trim() || synced.paseoModel || config.orchestratorProvider;
    const effectiveAccount = input.accountOverride?.trim() || synced.paseoAccountId || "auto";
    const effectiveThinking = input.thinkingOverride?.trim() || synced.paseoThinkingLevel || config.orchestratorThinkingLevel;
    const effectiveMode =
      input.modeOverride?.trim() || synced.paseoPermissionMode || config.orchestratorPermissionMode || "full_access";
    const agentStart = Date.now();
    const { agentId, replyText } = await runOrchestratorTurn({
      paseo,
      config,
      prompt: transcript,
      targetAgentId: input.targetAgentId,
      modelOverride: effectiveModel,
      thinkingOverride: effectiveThinking,
      accountOverride: effectiveAccount,
      modeOverride: effectiveMode,
    });
    agentMs = Date.now() - agentStart;

    const spokenText = toSpokenText(replyText, config.maxSpokenChars);
    const effectiveLang = input.language || (synced.voiceLanguage !== "auto" ? synced.voiceLanguage : "");
    const preferredLang = effectiveLang.toLowerCase().startsWith("it")
      ? "it"
      : effectiveLang.toLowerCase().startsWith("en")
        ? "en"
        : detectSpokenLanguage(transcript, "en");
    const detectedLanguage = detectSpokenLanguage(spokenText || transcript, preferredLang);

    let audioBase64 = "";
    let mimeType = "audio/wav";
    let durationMs = 0;
    if (!input.skipTts && spokenText) {
      const ttsStart = Date.now();
      try {
        const speech = await synthesizeSpeech({ text: spokenText, speed: config.ttsSpeed });
        ttsMs = Date.now() - ttsStart;
        audioBase64 = speech.base64;
        mimeType = speech.mimeType;
        durationMs = speech.durationMs;
      } catch (ttsErr) {
        // Non-fatal: Android falls back cleanly to on-device Neural TTS when host TTS is unavailable.
        ttsMs = Date.now() - ttsStart;
        console.warn("[ringly] Server TTS unavailable, falling back to client TTS:", ttsErr);
      }
    }

    const totalMs = Date.now() - startedAt;
    const record: PttTurnRecord = {
      turnId,
      createdAt: startedAt,
      source,
      transcript,
      replyText,
      spokenText,
      agentId,
      status: "ok",
      timings: { sttMs, agentMs, ttsMs, totalMs },
    };
    const out: PttTurnOutput = {
      turnId,
      transcript,
      replyText,
      spokenText,
      detectedLanguage,
      audioBase64,
      mimeType,
      durationMs,
      agentId,
      status: "ok",
      timings: record.timings,
    };
    cacheTurn(out);
    appendTurnRecord(record);
    emit({ type: "ptt_completed", turn: record, detectedLanguage, audioBase64, mimeType, durationMs });
    return out;
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    console.error("[ringly] PTT turn failed:", turnId, message);
    const totalMs = Date.now() - startedAt;
    const record: PttTurnRecord = {
      turnId,
      createdAt: startedAt,
      source,
      transcript,
      replyText: "",
      spokenText: "",
      agentId: "",
      status: "error",
      error: message,
      timings: { sttMs, agentMs, ttsMs, totalMs },
    };
    const out: PttTurnOutput = {
      turnId,
      transcript,
      replyText: "",
      spokenText: "",
      audioBase64: "",
      mimeType: "audio/wav",
      durationMs: 0,
      agentId: "",
      status: "error",
      error: message,
      timings: record.timings,
    };
    cacheTurn(out);
    appendTurnRecord(record);
    emit({ type: "ptt_completed", turn: record });
    return out;
  }
}

/**
 * Starts a push-to-talk turn: performs STT immediately and returns turnId + transcript,
 * while orchestrator + Kokoro TTS run asynchronously and push audio via ringly.events.
 */
export async function startAsyncPttTurn(params: {
  input: PttTurnInput;
  paseo: PaseoApi;
  config: RinglyConfig;
  emit: (event: RinglyEvent) => void;
}): Promise<PttStartOutput> {
  const { input, paseo, config, emit } = params;
  const turnId = crypto.randomUUID();
  const source = input.source ?? "ring_mic";
  const startedAt = Date.now();
  emit({ type: "ptt_started", turnId, source });

  try {
    const { transcript, sttMs } = await runSttStep(input, config);
    if (!transcript) {
      const timings = { sttMs, agentMs: 0, ttsMs: 0, totalMs: Date.now() - startedAt };
      const emptyRecord: PttTurnRecord = {
        turnId,
        createdAt: startedAt,
        source,
        transcript: "",
        replyText: "",
        spokenText: "",
        agentId: "",
        status: "empty_speech",
        timings,
      };
      const emptyOut: PttTurnOutput = {
        ...emptyRecord,
        audioBase64: "",
        mimeType: "audio/wav",
        durationMs: 0,
      };
      cacheTurn(emptyOut);
      appendTurnRecord(emptyRecord);
      emit({ type: "ptt_completed", turn: emptyRecord });
      return { turnId, transcript: "", status: "empty_speech", sttMs };
    }

    emit({ type: "ptt_transcribed", turnId, transcript });

    const pendingOut: PttTurnOutput = {
      turnId,
      transcript,
      replyText: "",
      spokenText: "",
      audioBase64: "",
      mimeType: "audio/wav",
      durationMs: 0,
      agentId: "",
      status: "pending",
      timings: { sttMs, agentMs: 0, ttsMs: 0, totalMs: Date.now() - startedAt },
    };
    cacheTurn(pendingOut);

    const job = activeAgentQueue.then(() =>
      finishOrchestratorAndTts({
        turnId,
        startedAt,
        source,
        transcript,
        sttMs,
        input,
        paseo,
        config,
        emit,
      }),
    );
    activeAgentQueue = job.catch(() => undefined);

    return { turnId, transcript, status: "pending", sttMs };
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    console.error("[ringly] PTT turn failed:", turnId, message);
    return { turnId, transcript: "", status: "error", sttMs: Date.now() - startedAt, error: message };
  }
}

export async function handlePttTurn(params: {
  input: PttTurnInput;
  paseo: PaseoApi;
  config: RinglyConfig;
  emit: (event: RinglyEvent) => void;
}): Promise<PttTurnOutput> {
  const { input, paseo, config, emit } = params;
  const turnId = crypto.randomUUID();
  const source = input.source ?? "ring_mic";
  const startedAt = Date.now();
  emit({ type: "ptt_started", turnId, source });

  const { transcript, sttMs } = await runSttStep(input, config);
  if (!transcript) {
    const timings = { sttMs, agentMs: 0, ttsMs: 0, totalMs: Date.now() - startedAt };
    const emptyRecord: PttTurnRecord = {
      turnId,
      createdAt: startedAt,
      source,
      transcript: "",
      replyText: "",
      spokenText: "",
      agentId: "",
      status: "empty_speech",
      timings,
    };
    appendTurnRecord(emptyRecord);
    emit({ type: "ptt_completed", turn: emptyRecord });
    return { ...emptyRecord, audioBase64: "", mimeType: "audio/wav", durationMs: 0 };
  }

  emit({ type: "ptt_transcribed", turnId, transcript });
  const job = activeAgentQueue.then(() =>
    finishOrchestratorAndTts({
      turnId,
      startedAt,
      source,
      transcript,
      sttMs,
      input,
      paseo,
      config,
      emit,
    }),
  );
  activeAgentQueue = job.catch(() => undefined);
  return job;
}
