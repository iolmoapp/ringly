/// <reference types="node" />
import { execFile } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { promisify } from "node:util";
import type { SpeechStatus } from "../shared/contracts";
import { cleanSttOutput } from "../shared/text";

const execFileAsync = promisify(execFile);

const TARGET_SAMPLE_RATE = 16_000;
const SILENCE_PEAK_THRESHOLD = 280;
const STT_THREADS = Math.max(2, Math.min(6, Math.floor((os.availableParallelism?.() ?? os.cpus().length) / 2)));
const TTS_THREADS = Math.max(2, Math.min(4, (os.availableParallelism?.() ?? os.cpus().length) - 1));

type TtsEngine =
  | {
      family: "kokoro";
      model: string;
      voices: string;
      tokens: string;
      dataDir?: string;
      lexicons?: string[];
      dictDir?: string;
      ruleFsts?: string[];
    }
  | { family: "kitten"; model: string; voices: string; tokens: string; dataDir?: string }
  | { family: "vits"; model: string; tokens: string; dataDir?: string };

type SttEngine =
  | { family: "transducer"; encoder: string; decoder: string; joiner: string; tokens: string }
  | { family: "whisper"; encoder: string; decoder: string; tokens: string }
  | { family: "sense_voice"; model: string; tokens: string }
  | { family: "dolphin"; model: string; tokens: string }
  | { family: "nemo_ctc"; model: string; tokens: string };

interface TtsSpec {
  label: string;
  extractedDir: string;
  engine: TtsEngine;
}

interface SttSpec {
  label: string;
  extractedDir: string;
  engine: SttEngine;
}

type ResolvedTts =
  | {
      provider: "local";
      modelId: string;
      label: string;
      dir: string;
      engine: TtsEngine;
      speakerId: number;
      speed: number;
    }
  | { provider: "openai"; apiKey?: string; endpoint: string; model: string; voice: string };

type ResolvedStt =
  | { provider: "local"; modelId: string; label: string; dir: string; engine: SttEngine; language?: string }
  | { provider: "openai"; apiKey?: string; endpoint: string; model: string; language?: string };

const PARAKEET_ENGINE: SttEngine = {
  family: "transducer",
  encoder: "encoder.int8.onnx",
  decoder: "decoder.int8.onnx",
  joiner: "joiner.int8.onnx",
  tokens: "tokens.txt",
};

const whisperSpec = (tag: string, label: string): SttSpec => ({
  label,
  extractedDir: `sherpa-onnx-whisper-${tag}`,
  engine: {
    family: "whisper",
    encoder: `${tag}-encoder.int8.onnx`,
    decoder: `${tag}-decoder.int8.onnx`,
    tokens: `${tag}-tokens.txt`,
  },
});

const TTS_CATALOG: Record<string, TtsSpec> = {
  "kokoro-en-v0_19": {
    label: "Kokoro (English)",
    extractedDir: "kokoro-en-v0_19",
    engine: { family: "kokoro", model: "model.onnx", voices: "voices.bin", tokens: "tokens.txt", dataDir: "espeak-ng-data" },
  },
  "kokoro-int8-en-v0_19": {
    label: "Kokoro Lite (English)",
    extractedDir: "kokoro-int8-en-v0_19",
    engine: { family: "kokoro", model: "model.int8.onnx", voices: "voices.bin", tokens: "tokens.txt", dataDir: "espeak-ng-data" },
  },
  "kokoro-int8-multi-lang-v1_1": {
    label: "Kokoro (Multi-lang)",
    extractedDir: "kokoro-int8-multi-lang-v1_1",
    engine: {
      family: "kokoro",
      model: "model.int8.onnx",
      voices: "voices.bin",
      tokens: "tokens.txt",
      dataDir: "espeak-ng-data",
      lexicons: ["lexicon-us-en.txt", "lexicon-zh.txt"],
      dictDir: "dict",
      ruleFsts: ["date-zh.fst", "phone-zh.fst", "number-zh.fst"],
    },
  },
};

const STT_CATALOG: Record<string, SttSpec> = {
  "parakeet-tdt-0.6b-v2-int8": {
    label: "Parakeet v2 (English)",
    extractedDir: "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
    engine: PARAKEET_ENGINE,
  },
  "parakeet-tdt-0.6b-v3-int8": {
    label: "Parakeet v3 (25 EU languages)",
    extractedDir: "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
    engine: PARAKEET_ENGINE,
  },
  "whisper-turbo": whisperSpec("turbo", "Whisper Turbo"),
  "whisper-base": whisperSpec("base", "Whisper Base"),
  "whisper-tiny-en": whisperSpec("tiny.en", "Whisper Tiny (English)"),
  "sense-voice-int8": {
    label: "SenseVoice",
    extractedDir: "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09",
    engine: { family: "sense_voice", model: "model.int8.onnx", tokens: "tokens.txt" },
  },
};

interface DaemonConfig {
  features?: {
    dictation?: { stt?: Record<string, unknown> };
    voiceMode?: { stt?: Record<string, unknown>; tts?: Record<string, unknown>; llm?: Record<string, unknown> };
  };
  providers?: {
    local?: { modelsDir?: unknown };
    openai?: { apiKey?: unknown; baseUrl?: unknown };
  };
}

function paseoHome(): string {
  const configured = process.env.PASEO_HOME?.trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), ".paseo");
}

export function readDaemonConfig(): DaemonConfig {
  try {
    return JSON.parse(fs.readFileSync(path.join(paseoHome(), "config.json"), "utf8")) as DaemonConfig;
  } catch {
    return {};
  }
}

function firstStr(...vals: unknown[]): string | undefined {
  for (const v of vals) {
    if (typeof v === "number" && Number.isFinite(v)) return String(v);
    if (typeof v === "string" && v.trim()) return v.trim();
  }
  return undefined;
}

function modelsDir(cfg: DaemonConfig): string {
  return (
    firstStr(process.env.PASEO_LOCAL_MODELS_DIR, cfg.providers?.local?.modelsDir) ??
    path.join(paseoHome(), "models", "local-speech")
  );
}

function requiredFiles(engine: TtsEngine | SttEngine): string[] {
  return Object.entries(engine).flatMap(([k, v]) =>
    k === "family" ? [] : typeof v === "string" ? [v] : Array.isArray(v) ? v : [],
  );
}

export function listLocalSttModels(): Array<{ id: string; label: string; downloaded: boolean }> {
  const cfg = readDaemonConfig();
  const dir = modelsDir(cfg);
  return Object.entries(STT_CATALOG)
    .map(([id, spec]) => ({
      id,
      label: spec.label,
      downloaded: requiredFiles(spec.engine).every((f) => fs.existsSync(path.join(dir, spec.extractedDir, f))),
    }))
    .sort((a, b) => Number(b.downloaded) - Number(a.downloaded) || a.label.localeCompare(b.label));
}

function resolveStt(modelOverride?: string, languageOverride?: string): ResolvedStt {
  const cfg = readDaemonConfig();
  const dir = modelsDir(cfg);
  const override = modelOverride?.trim();
  const language = languageOverride?.trim() || undefined;

  if (override && override !== "auto") {
    const spec = STT_CATALOG[override.toLowerCase()];
    if (!spec) throw new Error(`Unknown local STT model: ${override}`);
    return {
      provider: "local",
      modelId: override.toLowerCase(),
      label: spec.label,
      dir: path.join(dir, spec.extractedDir),
      engine: spec.engine,
      language,
    };
  }

  const dictStt = cfg.features?.dictation?.stt ?? {};
  const voiceStt = cfg.features?.voiceMode?.stt ?? {};
  const provider = (
    firstStr(process.env.PASEO_VOICE_STT_PROVIDER, voiceStt.provider, dictStt.provider) ?? "local"
  ).toLowerCase();

  if (provider === "openai") {
    const openai = voiceStt.provider === "openai" ? voiceStt : dictStt.provider === "openai" ? dictStt : {};
    const baseUrl =
      firstStr(openai.baseUrl, cfg.providers?.openai?.baseUrl, process.env.OPENAI_STT_BASE_URL, process.env.OPENAI_BASE_URL) ??
      "https://api.openai.com/v1";
    return {
      provider: "openai",
      apiKey: firstStr(openai.apiKey, cfg.providers?.openai?.apiKey, process.env.OPENAI_STT_API_KEY, process.env.OPENAI_API_KEY),
      endpoint: `${baseUrl.replace(/\/+$/, "")}/audio/transcriptions`,
      model: firstStr(process.env.STT_MODEL, openai.model) ?? "whisper-1",
      language: language ?? firstStr(openai.language),
    };
  }

  const local = voiceStt.provider === "local" ? voiceStt : dictStt.provider === "local" ? dictStt : {};
  const modelId = (
    firstStr(process.env.PASEO_VOICE_LOCAL_STT_MODEL, local.model) ?? "parakeet-tdt-0.6b-v3-int8"
  ).toLowerCase();
  const spec = STT_CATALOG[modelId] ?? STT_CATALOG["whisper-turbo"]!;
  return {
    provider: "local",
    modelId,
    label: spec.label,
    dir: path.join(dir, spec.extractedDir),
    engine: spec.engine,
    language: language ?? firstStr(local.language),
  };
}

function resolveTts(speedOverride?: number): ResolvedTts {
  const cfg = readDaemonConfig();
  const tts = cfg.features?.voiceMode?.tts ?? {};
  const provider = (firstStr(process.env.PASEO_VOICE_TTS_PROVIDER, tts.provider) ?? "local").toLowerCase();

  if (provider === "openai") {
    const openai = tts.provider === "openai" ? tts : {};
    const baseUrl =
      firstStr(openai.baseUrl, cfg.providers?.openai?.baseUrl, process.env.OPENAI_TTS_BASE_URL, process.env.OPENAI_BASE_URL) ??
      "https://api.openai.com/v1";
    return {
      provider: "openai",
      apiKey: firstStr(openai.apiKey, cfg.providers?.openai?.apiKey, process.env.OPENAI_TTS_API_KEY, process.env.OPENAI_API_KEY),
      endpoint: `${baseUrl.replace(/\/+$/, "")}/audio/speech`,
      model: firstStr(process.env.TTS_MODEL, openai.model) ?? "tts-1",
      voice: firstStr(process.env.TTS_VOICE, openai.voice) ?? "alloy",
    };
  }

  const local = tts.provider === "local" ? tts : {};
  const modelId = (firstStr(process.env.PASEO_VOICE_LOCAL_TTS_MODEL, local.model) ?? "kokoro-en-v0_19").toLowerCase();
  const spec = TTS_CATALOG[modelId] ?? TTS_CATALOG["kokoro-en-v0_19"]!;
  const speakerId = Number(firstStr(process.env.PASEO_VOICE_LOCAL_TTS_SPEAKER_ID, local.speakerId) ?? 0);
  const baseSpeed = Number(firstStr(process.env.PASEO_VOICE_LOCAL_TTS_SPEED, local.speed) ?? 1.0);
  const speed = speedOverride ?? baseSpeed;

  return {
    provider: "local",
    modelId,
    label: spec.label,
    dir: path.join(modelsDir(cfg), spec.extractedDir),
    engine: spec.engine,
    speakerId: Number.isInteger(speakerId) ? speakerId : 0,
    speed: Number.isFinite(speed) && speed > 0 ? speed : 1.0,
  };
}

let sherpaRuntimeAvailable: boolean | null = null;
let cachedSherpaModule: Record<string, unknown> | null = null;

export function hasLocalSpeechRuntime(): boolean {
  if (sherpaRuntimeAvailable !== null) return sherpaRuntimeAvailable;
  try {
    const mod = ["sherpa-onnx", "node"].join("-");
    cachedSherpaModule = require(mod) as Record<string, unknown>;
    sherpaRuntimeAvailable = Boolean(cachedSherpaModule);
  } catch {
    sherpaRuntimeAvailable = false;
  }
  return sherpaRuntimeAvailable;
}

function loadSherpa(): Record<string, unknown> {
  // Non-literal require uses Paseo daemon's bundled sherpa-onnx-node runtime.
  if (cachedSherpaModule) return cachedSherpaModule;
  try {
    const mod = ["sherpa-onnx", "node"].join("-");
    const loaded = require(mod) as Record<string, unknown>;
    cachedSherpaModule = loaded;
    sherpaRuntimeAvailable = true;
    return loaded;
  } catch (err) {
    sherpaRuntimeAvailable = false;
    const msg = err instanceof Error ? err.message : String(err);
    throw new Error(`Local STT unavailable on this host (sherpa-onnx-node missing: ${msg})`);
  }
}

interface LocalRecognizer {
  decodePcm16(pcm16: Buffer): Promise<string>;
  dispose(): void;
}

interface LocalTts {
  generate(text: string, sid: number, speed: number): Promise<{ samples: Float32Array | number[]; sampleRate: number }>;
  dispose(): void;
}

let sttCache: { key: string; ready: Promise<LocalRecognizer> } | null = null;
let ttsCache: { key: string; ready: Promise<LocalTts> } | null = null;
let sttQueue: Promise<unknown> = Promise.resolve();
let ttsQueue: Promise<unknown> = Promise.resolve();

function buildSttModelConfig(dir: string, engine: SttEngine, language?: string) {
  const f = (n: string) => path.join(dir, n);
  switch (engine.family) {
    case "transducer":
      return {
        transducer: { encoder: f(engine.encoder), decoder: f(engine.decoder), joiner: f(engine.joiner) },
        modelType: "nemo_transducer",
      };
    case "whisper":
      return {
        whisper: { encoder: f(engine.encoder), decoder: f(engine.decoder), language: language ?? "", task: "transcribe" },
      };
    case "sense_voice":
      return { senseVoice: { model: f(engine.model), language: language ?? "", useInverseTextNormalization: 1 } };
    case "dolphin":
      return { dolphin: { model: f(engine.model) } };
    case "nemo_ctc":
      return { nemoCtc: { model: f(engine.model) } };
  }
}

function pcm16ToFloat32(pcm16: Buffer): Float32Array | null {
  const n = pcm16.length >> 1;
  if (n === 0) return null;
  let peak = 0;
  for (let i = 0; i < n; i += 1) {
    const a = Math.abs(pcm16.readInt16LE(i * 2));
    if (a > peak) peak = a;
  }
  if (peak < SILENCE_PEAK_THRESHOLD) return null;
  const peakNorm = peak / 32768;
  const gain = peakNorm > 0 && peakNorm < 0.6 ? Math.min(40, 0.6 / peakNorm) : 1;
  const out = new Float32Array(n);
  for (let i = 0; i < n; i += 1) {
    const v = (pcm16.readInt16LE(i * 2) / 32768) * gain;
    out[i] = v > 1 ? 1 : v < -1 ? -1 : v;
  }
  return out;
}

/** Simple linear resampler for mono PCM16 when ring streams e.g. 8 kHz instead of 16 kHz. */
function resamplePcm16(pcm16: Buffer, fromRate: number, toRate: number): Buffer {
  if (fromRate === toRate) return pcm16;
  const inCount = pcm16.length >> 1;
  if (inCount < 2) return pcm16;
  const ratio = fromRate / toRate;
  const outCount = Math.max(1, Math.round(inCount / ratio));
  const out = Buffer.alloc(outCount * 2);
  for (let i = 0; i < outCount; i += 1) {
    const pos = i * ratio;
    const idx = Math.floor(pos);
    const frac = pos - idx;
    const s0 = pcm16.readInt16LE(Math.min(idx, inCount - 1) * 2);
    const s1 = pcm16.readInt16LE(Math.min(idx + 1, inCount - 1) * 2);
    const sample = Math.max(-32768, Math.min(32767, Math.round(s0 + (s1 - s0) * frac)));
    out.writeInt16LE(sample, i * 2);
  }
  return out;
}

function getLocalStt(stt: Extract<ResolvedStt, { provider: "local" }>): Promise<LocalRecognizer> {
  const key = `${stt.dir}|${stt.modelId}|${stt.language ?? ""}`;
  if (sttCache?.key === key) return sttCache.ready;
  if (sttCache) {
    const old = sttCache;
    void old.ready.then((r) => r.dispose()).catch(() => undefined);
  }
  const ready = (async (): Promise<LocalRecognizer> => {
    const missing = requiredFiles(stt.engine).filter((f) => !fs.existsSync(path.join(stt.dir, f)));
    if (missing.length) throw new Error(`Local STT unavailable: missing files in ${stt.dir}: ${missing.join(", ")}`);
    interface SherpaRec {
      createStream(): { acceptWaveform(x: { samples: Float32Array; sampleRate: number }): void; free?: () => void };
      decode(s: unknown): void;
      decodeAsync?: (s: unknown) => Promise<{ text?: string } | string>;
      getResult(s: unknown): { text?: string } | string;
      free?: () => void;
    }
    const sherpa = loadSherpa() as {
      OfflineRecognizer?: {
        new (c: unknown): SherpaRec;
        createAsync?: (c: unknown) => Promise<SherpaRec>;
      };
    };
    const Rec = sherpa.OfflineRecognizer;
    if (!Rec) throw new Error("sherpa-onnx-node OfflineRecognizer unavailable");
    const cfg = {
      featConfig: { sampleRate: TARGET_SAMPLE_RATE, featureDim: 80 },
      modelConfig: {
        ...buildSttModelConfig(stt.dir, stt.engine, stt.language),
        tokens: path.join(stt.dir, stt.engine.tokens),
        numThreads: STT_THREADS,
        provider: "cpu",
        debug: 0,
      },
      decodingMethod: "greedy_search",
      maxActivePaths: 4,
    };
    const rec: SherpaRec =
      typeof Rec.createAsync === "function" ? await Rec.createAsync(cfg) : new Rec(cfg);
    return {
      async decodePcm16(pcm16: Buffer) {
        const samples = pcm16ToFloat32(pcm16);
        if (!samples) return "";
        const job = sttQueue.then(async () => {
          const stream = rec.createStream();
          try {
            stream.acceptWaveform({ samples, sampleRate: TARGET_SAMPLE_RATE });
            const raw =
              typeof rec.decodeAsync === "function"
                ? await rec.decodeAsync(stream)
                : (rec.decode(stream), rec.getResult(stream));
            const text = typeof raw === "object" && raw && "text" in raw ? String(raw.text ?? "") : String(raw ?? "");
            return cleanSttOutput(text);
          } finally {
            stream.free?.();
          }
        });
        sttQueue = job.catch(() => undefined);
        return job;
      },
      dispose() {
        rec.free?.();
      },
    };
  })();
  sttCache = { key, ready };
  ready.catch(() => {
    if (sttCache?.ready === ready) sttCache = null;
  });
  return ready;
}

function getLocalTts(tts: Extract<ResolvedTts, { provider: "local" }>): Promise<LocalTts> {
  const key = `${tts.dir}|${tts.modelId}`;
  if (ttsCache?.key === key) return ttsCache.ready;
  if (ttsCache) {
    const old = ttsCache;
    void old.ready.then((r) => r.dispose()).catch(() => undefined);
  }
  const ready = (async (): Promise<LocalTts> => {
    const missing = requiredFiles(tts.engine).filter((f) => !fs.existsSync(path.join(tts.dir, f)));
    if (missing.length) throw new Error(`Missing local TTS files in ${tts.dir}: ${missing.join(", ")}`);
    const sherpa = loadSherpa() as {
      OfflineTts?: new (c: unknown) => {
        generateAsync(input: object): Promise<{ samples: Float32Array | number[]; sampleRate: number }>;
        free?: () => void;
      };
    };
    if (typeof sherpa.OfflineTts !== "function") throw new Error("sherpa-onnx-node OfflineTts unavailable");
    const f = (n: string) => path.join(tts.dir, n);
    const shared = { model: f(tts.engine.model), tokens: f(tts.engine.tokens), lengthScale: 1.0 };
    const block =
      tts.engine.family === "kokoro"
        ? {
            kokoro: {
              ...shared,
              voices: f(tts.engine.voices),
              dataDir: tts.engine.dataDir ? f(tts.engine.dataDir) : "",
              lexicon: (tts.engine.lexicons ?? []).map(f).join(","),
              dictDir: tts.engine.dictDir ? f(tts.engine.dictDir) : "",
            },
          }
        : tts.engine.family === "kitten"
          ? { kitten: { ...shared, voices: f(tts.engine.voices), dataDir: tts.engine.dataDir ? f(tts.engine.dataDir) : "" } }
          : { vits: { ...shared, dataDir: tts.engine.dataDir ? f(tts.engine.dataDir) : "" } };

    const engine = new sherpa.OfflineTts({
      model: { numThreads: TTS_THREADS, debug: false, provider: "cpu", ...block },
      maxNumSentences: 1,
      ruleFsts: tts.engine.family === "kokoro" ? (tts.engine.ruleFsts ?? []).map(f).join(",") : "",
    });
    return {
      generate: (text, sid, speed) => engine.generateAsync({ text, sid, speed, enableExternalBuffer: false }),
      dispose: () => engine.free?.(),
    };
  })();
  ttsCache = { key, ready };
  ready.catch(() => {
    if (ttsCache?.ready === ready) ttsCache = null;
  });
  return ready;
}

function encodeWavFromPcm16(pcm16: Buffer, sampleRate = TARGET_SAMPLE_RATE): Buffer {
  const header = Buffer.alloc(44);
  header.write("RIFF", 0);
  header.writeUInt32LE(36 + pcm16.length, 4);
  header.write("WAVE", 8);
  header.write("fmt ", 12);
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(1, 22);
  header.writeUInt32LE(sampleRate, 24);
  header.writeUInt32LE(sampleRate * 2, 28);
  header.writeUInt16LE(2, 32);
  header.writeUInt16LE(16, 34);
  header.write("data", 36);
  header.writeUInt32LE(pcm16.length, 40);
  return Buffer.concat([header, pcm16]);
}

function encodeWavFloat32(samples: ArrayLike<number>, sampleRate: number): { wav: Buffer; durationMs: number } {
  const threshold = 0.01;
  let start = 0;
  let end = samples.length;
  while (start < end && Math.abs(samples[start]!) < threshold) start += 1;
  while (end > start && Math.abs(samples[end - 1]!) < threshold) end -= 1;
  start = Math.max(0, start - Math.round(sampleRate * 0.03));
  end = Math.min(samples.length, end + Math.round(sampleRate * 0.12));
  const count = Math.max(0, end - start);
  const pcm = Buffer.alloc(count * 2);
  for (let i = 0; i < count; i += 1) {
    const v = Math.max(-1, Math.min(1, samples[start + i]!));
    pcm.writeInt16LE(Math.round(v < 0 ? v * 0x8000 : v * 0x7fff), i * 2);
  }
  return { wav: encodeWavFromPcm16(pcm, sampleRate), durationMs: Math.round((count / sampleRate) * 1000) };
}

function extractWavPcm(wav: Buffer): { pcm: Buffer; sampleRate: number } {
  const sampleRate = wav.length >= 28 ? wav.readUInt32LE(24) : TARGET_SAMPLE_RATE;
  let offset = 12;
  while (offset + 8 <= wav.length) {
    const id = wav.toString("ascii", offset, offset + 4);
    const size = wav.readUInt32LE(offset + 4);
    if (id === "data") {
      return { pcm: wav.subarray(offset + 8, Math.min(wav.length, offset + 8 + size)), sampleRate };
    }
    offset += 8 + size + (size % 2);
  }
  return { pcm: wav.subarray(44), sampleRate };
}

async function decodeCompressedToPcm16(bytes: Buffer, ext: string): Promise<Buffer> {
  const tmpIn = path.join(os.tmpdir(), `ringly-${crypto.randomUUID()}.${ext}`);
  const tmpOut = `${tmpIn}.wav`;
  fs.writeFileSync(tmpIn, bytes);
  try {
    if (process.platform === "darwin") {
      await execFileAsync("afconvert", ["-f", "WAVE", "-d", "LEI16@16000", "-c", "1", tmpIn, tmpOut]);
    } else {
      await execFileAsync("ffmpeg", ["-y", "-i", tmpIn, "-ar", "16000", "-ac", "1", "-f", "wav", tmpOut]);
    }
    return extractWavPcm(fs.readFileSync(tmpOut)).pcm;
  } finally {
    try { fs.unlinkSync(tmpIn); } catch { /* ignore */ }
    try { fs.unlinkSync(tmpOut); } catch { /* ignore */ }
  }
}

export async function transcribeAudio(params: {
  audioBase64: string;
  format: "pcm16" | "wav" | "m4a" | "mp4" | "webm";
  sampleRate?: number;
  modelOverride?: string;
  language?: string;
}): Promise<string> {
  const bytes = Buffer.from(params.audioBase64, "base64");
  if (bytes.length === 0) return "";
  const stt = resolveStt(params.modelOverride, params.language);

  if (stt.provider === "openai") {
    if (!stt.apiKey) throw new Error("OpenAI STT selected but API key is missing.");
    const uploadBytes =
      params.format === "pcm16" ? encodeWavFromPcm16(bytes, params.sampleRate ?? TARGET_SAMPLE_RATE) : bytes;
    const ext = params.format === "pcm16" ? "wav" : params.format;
    const form = new FormData();
    form.append("file", new Blob([new Uint8Array(uploadBytes)], { type: `audio/${ext}` }), `ptt.${ext}`);
    form.append("model", stt.model);
    if (stt.language) form.append("language", stt.language);
    const resp = await fetch(stt.endpoint, {
      method: "POST",
      headers: { Authorization: `Bearer ${stt.apiKey}` },
      body: form as unknown as RequestInit["body"],
      signal: AbortSignal.timeout(45_000) as unknown as RequestInit["signal"],
    });
    if (!resp.ok) throw new Error(`STT HTTP ${resp.status}: ${(await resp.text()).slice(0, 160)}`);
    const json = (await resp.json()) as { text?: string };
    return cleanSttOutput(json.text ?? "");
  }

  let pcm16: Buffer;
  if (params.format === "pcm16") {
    pcm16 = resamplePcm16(bytes, params.sampleRate ?? TARGET_SAMPLE_RATE, TARGET_SAMPLE_RATE);
  } else if (params.format === "wav") {
    const parsed = extractWavPcm(bytes);
    pcm16 = resamplePcm16(parsed.pcm, parsed.sampleRate, TARGET_SAMPLE_RATE);
  } else {
    pcm16 = await decodeCompressedToPcm16(bytes, params.format);
  }

  const rec = await getLocalStt(stt);
  return rec.decodePcm16(pcm16);
}

export async function synthesizeSpeech(params: {
  text: string;
  speed?: number;
}): Promise<{ base64: string; mimeType: string; durationMs: number }> {
  const text = params.text.trim();
  if (!text) return { base64: "", mimeType: "audio/wav", durationMs: 0 };
  const tts = resolveTts(params.speed);

  if (tts.provider === "openai") {
    if (!tts.apiKey) throw new Error("OpenAI TTS selected but API key is missing.");
    const resp = await fetch(tts.endpoint, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${tts.apiKey}` },
      body: JSON.stringify({ model: tts.model, voice: tts.voice, input: text, response_format: "mp3" }),
      signal: AbortSignal.timeout(60_000) as unknown as RequestInit["signal"],
    });
    if (!resp.ok) throw new Error(`TTS HTTP ${resp.status}: ${(await resp.text()).slice(0, 160)}`);
    const buf = Buffer.from(await resp.arrayBuffer());
    return { base64: buf.toString("base64"), mimeType: "audio/mpeg", durationMs: 0 };
  }

  const engine = await getLocalTts(tts);
  const job = ttsQueue.then(() => engine.generate(text, tts.speakerId, tts.speed));
  ttsQueue = job.catch(() => undefined);
  const audio = await job;
  const { wav, durationMs } = encodeWavFloat32(audio.samples, audio.sampleRate);
  return { base64: wav.toString("base64"), mimeType: "audio/wav", durationMs };
}

export async function checkSpeechStatus(modelOverride?: string): Promise<{ stt: SpeechStatus; tts: SpeechStatus }> {
  let sttStatus: SpeechStatus;
  try {
    const stt = resolveStt(modelOverride);
    if (stt.provider === "openai") {
      sttStatus = {
        ok: Boolean(stt.apiKey),
        label: `OpenAI · ${stt.model}`,
        provider: "openai",
        modelId: stt.model,
        problem: stt.apiKey ? undefined : "Missing OpenAI STT API key",
      };
    } else if (!hasLocalSpeechRuntime()) {
      sttStatus = {
        ok: false,
        label: stt.label,
        provider: "local",
        modelId: stt.modelId,
        problem: "Local STT unavailable on this host (uses phone Neural STT)",
      };
    } else {
      const missing = requiredFiles(stt.engine).filter((f) => !fs.existsSync(path.join(stt.dir, f)));
      sttStatus = {
        ok: missing.length === 0,
        label: stt.label,
        provider: "local",
        modelId: stt.modelId,
        problem: missing.length ? `Model not downloaded (${missing[0]})` : undefined,
      };
    }
  } catch (err) {
    sttStatus = { ok: false, label: "STT error", provider: "unknown", problem: err instanceof Error ? err.message : String(err) };
  }

  let ttsStatus: SpeechStatus;
  try {
    const tts = resolveTts();
    if (tts.provider === "openai") {
      ttsStatus = {
        ok: Boolean(tts.apiKey),
        label: `OpenAI · ${tts.voice}`,
        provider: "openai",
        modelId: tts.model,
        problem: tts.apiKey ? undefined : "Missing OpenAI TTS API key",
      };
    } else if (!hasLocalSpeechRuntime()) {
      ttsStatus = {
        ok: false,
        label: tts.label,
        provider: "local",
        modelId: tts.modelId,
        problem: "Local TTS unavailable on this host (uses phone Neural TTS)",
      };
    } else {
      const missing = requiredFiles(tts.engine).filter((f) => !fs.existsSync(path.join(tts.dir, f)));
      ttsStatus = {
        ok: missing.length === 0,
        label: tts.label,
        provider: "local",
        modelId: tts.modelId,
        problem: missing.length ? `Voice not downloaded (${missing[0]})` : undefined,
      };
    }
  } catch (err) {
    ttsStatus = { ok: false, label: "TTS error", provider: "unknown", problem: err instanceof Error ? err.message : String(err) };
  }

  return { stt: sttStatus, tts: ttsStatus };
}

export function disposeSpeechEngines(): void {
  if (sttCache) {
    const old = sttCache;
    sttCache = null;
    void old.ready.then((r) => r.dispose()).catch(() => undefined);
  }
  if (ttsCache) {
    const old = ttsCache;
    ttsCache = null;
    void old.ready.then((r) => r.dispose()).catch(() => undefined);
  }
}
