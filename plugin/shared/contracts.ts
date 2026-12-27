import { defineRpc, defineSettings, defineSubscription } from "@getpaseo/plugin";
import { z } from "zod";

export const RINGLY_SETTINGS_ID = "ringly";

export const speakPolicySchema = z.enum(["always", "earbuds", "never"]);
export const ttsModeSchema = z.enum(["phone_neural", "paseo_server"]);
export const voiceLanguageSchema = z.enum(["auto", "it", "en"]);
export const voicePlatformIdSchema = z.enum(["paseo", "gemini_assistant"]);
export const micSourceIdSchema = z.enum(["ring", "earbuds", "phone"]);
export const idleChatActionSchema = z.enum(["archive", "delete"]);
export const gestureActionSchema = z.enum([
  "media_play_pause",
  "media_next",
  "media_prev",
  "read_status",
  "tasker_only",
  "none",
]);

export const syncedSettingsSchema = z.object({
  // 2 Voice Platforms: individual enable toggles + priority order
  paseoEnabled: z.boolean().catch(true),
  geminiAssistantEnabled: z.boolean().catch(true),
  platformPriority: z
    .array(voicePlatformIdSchema)
    .min(1)
    .catch(["paseo", "gemini_assistant"]),

  // Paseo model, account, project, idle chat timeout/action, thinking, TTS & output
  paseoModel: z.string().catch("auto"),
  paseoAccountId: z.string().catch("auto"),
  paseoProjectPath: z.string().catch("/"),
  paseoAutoArchiveMin: z.number().int().min(0).max(10080).catch(30),
  paseoAutoArchiveAction: idleChatActionSchema.catch("archive"),
  paseoThinkingLevel: z.string().catch("auto"),
  paseoSpeakPolicy: speakPolicySchema.catch("earbuds"),
  paseoTtsMode: ttsModeSchema.catch("phone_neural"),
  voiceLanguage: voiceLanguageSchema.catch("auto"),

  // Gemini Assistant (native Gem CLI protocol): account, model, thinking level, idle reset timer
  gemAccountId: z.string().catch("auto"),
  gemModel: z.string().catch("auto"),
  gemThinkingLevel: z.string().catch("auto"),
  gemIdleResetMin: z.number().int().min(0).max(10080).catch(30),

  // Audio I/O priority
  micInputOrder: z
    .array(micSourceIdSchema)
    .min(1)
    .catch(["ring", "earbuds", "phone"]),
  outputPolicy: speakPolicySchema.catch("earbuds"),

  // Ring gestures & Tasker (Hold Voice always uses Platforms priority order; all gesture slots default to Tasker)
  holdVoiceEnabled: z.boolean().catch(true),
  holdStartAction: gestureActionSchema.catch("tasker_only"),
  holdEndAction: gestureActionSchema.catch("tasker_only"),
  tap1Action: gestureActionSchema.catch("tasker_only"),
  tap2Action: gestureActionSchema.catch("tasker_only"),
  tap3Action: gestureActionSchema.catch("tasker_only"),
  tap4Action: gestureActionSchema.catch("tasker_only"),
  tapsOnlyWhenLocked: z.boolean().catch(false),
  taskerBroadcastsEnabled: z.boolean().catch(true),

  // Periodic health monitoring intervals (minutes; 0 = off) & daily Health Connect auto-export
  vitalsIntervalMin: z.number().int().min(0).max(1440).catch(60),
  hrIntervalMin: z.number().int().min(0).max(1440).catch(60),
  spo2IntervalMin: z.number().int().min(0).max(1440).catch(60),
  stepsSyncIntervalMin: z.number().int().min(0).max(1440).catch(30),
  autoHealthExportDaily: z.boolean().catch(true),

  updatedAt: z.number().catch(0),
});

export type SyncedSettings = z.output<typeof syncedSettingsSchema>;

export const DEFAULT_SYNCED_SETTINGS: Readonly<SyncedSettings> = {
  paseoEnabled: true,
  geminiAssistantEnabled: true,
  platformPriority: ["paseo", "gemini_assistant"],
  paseoModel: "auto",
  paseoAccountId: "auto",
  paseoProjectPath: "/",
  paseoAutoArchiveMin: 30,
  paseoAutoArchiveAction: "archive",
  paseoThinkingLevel: "auto",
  paseoSpeakPolicy: "earbuds",
  paseoTtsMode: "phone_neural",
  voiceLanguage: "auto",
  gemAccountId: "auto",
  gemModel: "auto",
  gemThinkingLevel: "auto",
  gemIdleResetMin: 30,
  micInputOrder: ["ring", "earbuds", "phone"],
  outputPolicy: "earbuds",
  holdVoiceEnabled: true,
  holdStartAction: "tasker_only",
  holdEndAction: "tasker_only",
  tap1Action: "tasker_only",
  tap2Action: "tasker_only",
  tap3Action: "tasker_only",
  tap4Action: "tasker_only",
  tapsOnlyWhenLocked: false,
  taskerBroadcastsEnabled: true,
  vitalsIntervalMin: 60,
  hrIntervalMin: 60,
  spo2IntervalMin: 60,
  stepsSyncIntervalMin: 30,
  autoHealthExportDaily: true,
  updatedAt: 0,
};

export const ringlyConfigSchema = z.object({
  orchestratorProvider: z.string().catch("auto"),
  orchestratorThinkingLevel: z.string().catch("auto"),
  orchestratorAgentId: z.string().catch(""),
  sttModelOverride: z.string().catch("auto"),
  ttsSpeed: z.number().min(0.5).max(2.0).catch(1.05),
  language: z.string().catch(""),
  maxSpokenChars: z.number().int().min(120).max(4000).catch(900),
  systemPromptExtra: z.string().catch(""),
});

export type RinglyConfig = z.output<typeof ringlyConfigSchema>;

export const DEFAULT_RINGLY_CONFIG: Readonly<RinglyConfig> = {
  orchestratorProvider: "auto",
  orchestratorThinkingLevel: "auto",
  orchestratorAgentId: "",
  sttModelOverride: "auto",
  ttsSpeed: 1.05,
  language: "",
  maxSpokenChars: 900,
  systemPromptExtra: "",
};

export const ringlySettings = defineSettings({
  id: RINGLY_SETTINGS_ID,
  scope: "host",
  version: 1,
  schema: ringlyConfigSchema,
});

export const speechStatusSchema = z.object({
  ok: z.boolean(),
  label: z.string(),
  provider: z.enum(["local", "openai", "unknown"]).optional(),
  modelId: z.string().optional(),
  problem: z.string().optional(),
});

export type SpeechStatus = z.output<typeof speechStatusSchema>;

export const ringDeviceSchema = z.object({
  name: z.string().optional(),
  address: z.string().optional(),
  battery: z.number().min(0).max(100).optional(),
  charging: z.boolean().optional(),
  firmware: z.string().optional(),
  micMode: z.enum(["ring_mic", "phone_mic"]).optional(),
  connected: z.boolean().optional(),
  findingRing: z.boolean().optional(),
  earbudsConnected: z.boolean().optional(),
  earbudsHasMic: z.boolean().optional(),
  readLogsGranted: z.boolean().optional(),
  batteryUnrestricted: z.boolean().optional(),
  autostartConfigured: z.boolean().optional(),
  companionBound: z.boolean().optional(),
  gemAccountCount: z.number().int().min(0).optional(),
  gemActiveEmail: z.string().optional(),
  gemModelLabel: z.string().optional(),
  gemAvailableModels: z
    .array(
      z.object({
        id: z.string(),
        title: z.string(),
        description: z.string().optional(),
      }),
    )
    .optional(),
  gemSkillsCount: z.number().int().min(0).optional(),
  gemMcpCount: z.number().int().min(0).optional(),
  gemLastChatId: z.string().optional(),
  measuringHr: z.boolean().optional(),
  measuringSpo2: z.boolean().optional(),
  vitalsStatusText: z.string().optional(),
  nextVitalsAutoAt: z.number().optional(),
  syncingSteps: z.boolean().optional(),
  syncingSleep: z.boolean().optional(),
  lastSeenAt: z.number().optional(),
});

export type RingDeviceInfo = z.output<typeof ringDeviceSchema>;

export const heartRateSampleSchema = z.object({
  timestamp: z.number(),
  bpm: z.number().min(20).max(260),
  min: z.number().min(20).max(260).optional(),
  max: z.number().min(20).max(260).optional(),
  manual: z.boolean().optional(),
});

export const spo2SampleSchema = z.object({
  timestamp: z.number(),
  percent: z.number().min(50).max(100),
  min: z.number().min(50).max(100).optional(),
  max: z.number().min(50).max(100).optional(),
  manual: z.boolean().optional(),
});

export const combinedVitalSampleSchema = z.object({
  timestamp: z.number(),
  hrAvg: z.number().min(20).max(260).optional(),
  hrMin: z.number().min(20).max(260).optional(),
  hrMax: z.number().min(20).max(260).optional(),
  spo2: z.number().min(50).max(100).optional(),
  manual: z.boolean().optional(),
});

export const stepDaySchema = z.object({
  date: z.string(), // YYYY-MM-DD
  steps: z.number().int().min(0),
  distanceMeters: z.number().min(0).optional(),
  calories: z.number().min(0).optional(),
});

export const sleepSegmentSchema = z.object({
  start: z.number(),
  end: z.number(),
  stage: z.enum(["awake", "light", "deep", "rem", "unknown"]),
});

export const sleepDaySchema = z.object({
  date: z.string(), // YYYY-MM-DD
  totalMinutes: z.number().int().min(0),
  deepMinutes: z.number().int().min(0).optional(),
  lightMinutes: z.number().int().min(0).optional(),
  remMinutes: z.number().int().min(0).optional(),
  awakeMinutes: z.number().int().min(0).optional(),
  segments: z.array(sleepSegmentSchema).optional(),
});

export const pttTurnRecordSchema = z.object({
  turnId: z.string(),
  createdAt: z.number(),
  source: z.enum(["ring_mic", "phone_mic", "paseo_ui", "cli_test"]),
  transcript: z.string(),
  replyText: z.string(),
  spokenText: z.string(),
  agentId: z.string(),
  status: z.enum(["ok", "empty_speech", "error"]),
  error: z.string().optional(),
  timings: z.object({
    sttMs: z.number(),
    agentMs: z.number(),
    ttsMs: z.number(),
    totalMs: z.number(),
  }),
});

export type PttTurnRecord = z.output<typeof pttTurnRecordSchema>;

export const pttTurnInputSchema = z.object({
  audioBase64: z.string().optional(),
  format: z.enum(["pcm16", "wav", "m4a", "mp4", "webm"]).optional(),
  sampleRate: z.number().int().min(8000).max(48000).optional(),
  textOverride: z.string().max(4000).optional(),
  source: z.enum(["ring_mic", "phone_mic", "paseo_ui", "cli_test"]).optional(),
  targetAgentId: z.string().optional(),
  modelOverride: z.string().optional(),
  accountOverride: z.string().optional(),
  thinkingOverride: z.string().optional(),
  language: z.string().optional(),
  skipTts: z.boolean().optional(),
});

export const pttTurnOutputSchema = z.object({
  turnId: z.string(),
  transcript: z.string(),
  replyText: z.string(),
  spokenText: z.string(),
  detectedLanguage: z.string().optional(),
  audioBase64: z.string(),
  mimeType: z.string(),
  durationMs: z.number(),
  agentId: z.string(),
  status: z.enum(["pending", "ok", "empty_speech", "error"]),
  error: z.string().optional(),
  timings: z.object({
    sttMs: z.number(),
    agentMs: z.number(),
    ttsMs: z.number(),
    totalMs: z.number(),
  }),
});

/** Runs fast STT immediately and starts orchestrator + TTS asynchronously (avoids 30s RPC timeout). */
export const pttStartRpc = defineRpc({
  name: "ringly.ptt.start",
  input: pttTurnInputSchema,
  output: z.object({
    turnId: z.string(),
    transcript: z.string(),
    status: z.enum(["pending", "empty_speech", "error"]),
    sttMs: z.number(),
    error: z.string().optional(),
  }),
});

/** Fetches the latest state (and cached audio) of an async PTT turn by ID. */
export const pttGetTurnRpc = defineRpc({
  name: "ringly.ptt.get_turn",
  input: z.object({ turnId: z.string() }),
  output: pttTurnOutputSchema.nullable(),
});

/** Synchronous PTT turn for short/fast turns; prefer ringly.ptt.start + ringly.events for mobile. */
export const pttTurnRpc = defineRpc({
  name: "ringly.ptt.turn",
  input: pttTurnInputSchema,
  output: pttTurnOutputSchema,
});

export const ringlyHealthSyncRpc = defineRpc({
  name: "ringly.health.sync",
  input: z.object({
    device: ringDeviceSchema.optional(),
    heartRate: z.array(heartRateSampleSchema).optional(),
    spo2: z.array(spo2SampleSchema).optional(),
    steps: z.array(stepDaySchema).optional(),
    sleep: z.array(sleepDaySchema).optional(),
  }),
  output: z.object({
    ok: z.boolean(),
    syncedAt: z.number(),
    counts: z.object({
      heartRate: z.number(),
      spo2: z.number(),
      steps: z.number(),
      sleep: z.number(),
    }),
  }),
});

export const healthSummarySchema = z.object({
  device: ringDeviceSchema.nullable(),
  lastSyncedAt: z.number().nullable(),
  latestHeartRate: heartRateSampleSchema.nullable(),
  latestSpo2: spo2SampleSchema.nullable(),
  latestVitals: combinedVitalSampleSchema.nullable(),
  todaySteps: stepDaySchema.nullable(),
  latestSleep: sleepDaySchema.nullable(),
  recentHeartRate: z.array(heartRateSampleSchema),
  recentSpo2: z.array(spo2SampleSchema),
  recentVitals: z.array(combinedVitalSampleSchema),
  dailySteps: z.array(stepDaySchema),
  dailySleep: z.array(sleepDaySchema),
});

export type HealthSummary = z.output<typeof healthSummarySchema>;

export const ringlyHealthSummaryRpc = defineRpc({
  name: "ringly.health.summary",
  input: z.object({
    days: z.number().int().min(1).max(30).optional(),
  }),
  output: healthSummarySchema,
});

export const ringlyStatusRpc = defineRpc({
  name: "ringly.status",
  input: z.object({}),
  output: z.object({
    stt: speechStatusSchema,
    tts: speechStatusSchema,
    orchestratorAgentId: z.string().nullable(),
    orchestratorProvider: z.string(),
    device: ringDeviceSchema.nullable(),
    health: healthSummarySchema,
    syncedSettings: syncedSettingsSchema,
    recentTurns: z.array(pttTurnRecordSchema),
    availableSttModels: z.array(
      z.object({
        id: z.string(),
        label: z.string(),
        downloaded: z.boolean(),
      }),
    ),
  }),
});

export const ringlySettingsGetRpc = defineRpc({
  name: "ringly.settings.get",
  input: z.object({}),
  output: z.object({
    settings: syncedSettingsSchema,
  }),
});

export const ringlySettingsUpdateRpc = defineRpc({
  name: "ringly.settings.update",
  input: z.object({
    patch: syncedSettingsSchema.partial(),
    source: z.enum(["paseo", "android"]).optional(),
    updatedAt: z.number().optional(),
    force: z.boolean().optional(),
  }),
  output: z.object({
    settings: syncedSettingsSchema,
  }),
});

export const ringCommandTypeSchema = z.enum([
  "sync_health",
  "find_ring",
  "stop_find_ring",
  "measure_vitals",
  "measure_hr",
  "measure_spo2",
  "reconnect_ring",
  "disconnect_ring",
  "export_health_connect",
  "test_gemini_assistant",
  "new_gem_chat",
]);

export const ringlyCommandRpc = defineRpc({
  name: "ringly.ring.command",
  input: z.object({
    command: ringCommandTypeSchema,
  }),
  output: z.object({
    ok: z.boolean(),
  }),
});

export const ringlySynthesizeRpc = defineRpc({
  name: "ringly.speech.synthesize",
  input: z.object({
    text: z.string().min(1).max(4000),
    speed: z.number().min(0.5).max(2.0).optional(),
  }),
  output: z.object({
    base64: z.string(),
    mimeType: z.string(),
    durationMs: z.number(),
  }),
});

export const thinkingOptionSchema = z.object({
  id: z.string(),
  label: z.string(),
});

export const paseoAccountSchema = z.object({
  id: z.string(),
  label: z.string(),
  email: z.string().optional(),
  isDefaultAgy: z.boolean().optional(),
  isDefaultWeb: z.boolean().optional(),
});

export type PaseoAccountOption = z.output<typeof paseoAccountSchema>;

export const paseoProjectSchema = z.object({
  id: z.string(),
  name: z.string(),
  path: z.string(),
});

export type PaseoProjectOption = z.output<typeof paseoProjectSchema>;

export const importedSkillItemSchema = z.object({
  name: z.string(),
  description: z.string(),
  content: z.string(),
  enabled: z.boolean(),
});

export type ImportedSkillItem = z.output<typeof importedSkillItemSchema>;

export const importedMcpItemSchema = z.object({
  name: z.string(),
  transport: z.enum(["http", "sse"]),
  url: z.string(),
  description: z.string(),
  enabled: z.boolean(),
  requiresAuth: z.boolean(),
});

export type ImportedMcpItem = z.output<typeof importedMcpItemSchema>;

/** Explicit user-triggered import of plain Markdown skills from Skillsly (zero secrets). */
export const ringlySkillslyExportRpc = defineRpc({
  name: "ringly.skillsly.export",
  input: z.object({}),
  output: z.object({
    installed: z.boolean(),
    skills: z.array(importedSkillItemSchema),
  }),
});

/** Explicit user-triggered import of non-secret remote HTTP/SSE MCP endpoints from MCPsly (all auth headers stripped). */
export const ringlyMcpslyExportRpc = defineRpc({
  name: "ringly.mcpsly.export",
  input: z.object({}),
  output: z.object({
    installed: z.boolean(),
    servers: z.array(importedMcpItemSchema),
    skippedStdioCount: z.number().int().min(0),
  }),
});

export const ringlyProvidersListRpc = defineRpc({
  name: "ringly.providers.list",
  input: z.object({}),
  output: z.object({
    defaultProvider: z.string(),
    models: z.array(
      z.object({
        id: z.string(),
        label: z.string(),
        provider: z.string(),
        thinkingOptions: z.array(thinkingOptionSchema).optional(),
        defaultThinkingOptionId: z.string().optional(),
      }),
    ),
    accounts: z.array(paseoAccountSchema).optional(),
    projects: z.array(paseoProjectSchema).optional(),
    skillslyInstalled: z.boolean().optional(),
    mcpslyInstalled: z.boolean().optional(),
  }),
});

export const ringlyEventSchema = z.discriminatedUnion("type", [
  z.object({
    type: z.literal("ptt_started"),
    turnId: z.string(),
    source: z.enum(["ring_mic", "phone_mic", "paseo_ui", "cli_test"]),
  }),
  z.object({
    type: z.literal("ptt_transcribed"),
    turnId: z.string(),
    transcript: z.string(),
  }),
  z.object({
    type: z.literal("ptt_completed"),
    turn: pttTurnRecordSchema,
    detectedLanguage: z.string().optional(),
    audioBase64: z.string().optional(),
    mimeType: z.string().optional(),
    durationMs: z.number().optional(),
  }),
  z.object({
    type: z.literal("health_synced"),
    syncedAt: z.number(),
    battery: z.number().optional(),
  }),
  z.object({
    type: z.literal("settings_synced"),
    settings: syncedSettingsSchema,
    source: z.enum(["paseo", "android"]),
  }),
  z.object({
    type: z.literal("ring_command"),
    command: ringCommandTypeSchema,
  }),
  z.object({
    type: z.literal("settings_changed"),
    revision: z.string(),
  }),
]);

export type RinglyEvent = z.output<typeof ringlyEventSchema>;

export const ringlyEventsSub = defineSubscription({
  name: "ringly.events",
  input: z.object({}),
  event: ringlyEventSchema,
});
