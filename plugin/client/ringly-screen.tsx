import {
  type PluginScreenProps,
  useRpc,
  useSubscription,
} from "@getpaseo/plugin/client";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useMemo, useState } from "react";
import { Pressable, ScrollView, Switch, Text, TextInput, View } from "react-native";
import {
  DEFAULT_SYNCED_SETTINGS,
  ringlyCommandRpc,
  ringlyEventsSub,
  ringlyProvidersListRpc,
  ringlySettingsUpdateRpc,
  ringlyStatusRpc,
  type SyncedSettings,
} from "../shared/contracts";

type TabId = "platforms" | "orbit" | "settings";
type HealthMetricId = "vitals" | "steps" | "sleep";
type VoicePlatformId = "paseo" | "gemini_assistant";
type MicSourceId = "ring" | "earbuds" | "phone";
type GestureSlotId = "holdStartAction" | "holdEndAction" | "tap1Action" | "tap2Action" | "tap3Action" | "tap4Action";

type PickerModalState =
  | null
  | { kind: "language" }
  | { kind: "output" }
  | { kind: "paseoModel" }
  | { kind: "paseoAccount" }
  | { kind: "paseoProject" }
  | { kind: "paseoAutoArchive" }
  | { kind: "paseoAutoArchiveAction" }
  | { kind: "paseoThinking" }
  | { kind: "ttsMode" }
  | { kind: "gemModel" }
  | { kind: "gemThinking" }
  | { kind: "gemIdleReset" }
  | { kind: "gesture"; slot: GestureSlotId; title: string }
  | { kind: "interval"; metric: HealthMetricId; title: string };

// Exact 1-to-1 Ringly Saturn Superwallpaper Palette (tuned to match Android AMOLED richness)
const C_BG = "#050C0B";
const C_NAV_BG = "#081412";
const C_CARD = "#0B1715";
const C_CARD_BORDER = "#17332E";
const C_SURFACE = "#102320";
const C_SURFACE_BORDER = "#1F443D";
const C_INPUT = "#071210";
const C_TAB_ACTIVE = "#122D28";
const C_TEAL_BORDER = "#1F6B5E";
const C_TEAL_DARK = "#134E4A";
const C_EMERALD = "#22D37A";
const C_BTN_EMERALD = "#18C984";
const C_TEAL = "#14B8A6";
const C_BTN_TEAL = "#18B8B0";
const C_TEAL_BRIGHT = "#2DD4BF";
const C_DEEP_TEAL = "#0D9488";
const C_CYAN = "#38BDF8";
const C_ICE_BLUE = "#7DD3FC";
const C_TEXT = "#ECFDF8";
const C_MUTED = "#7FA9A0";
const C_GREY_OFF = "#7D8A90";
const C_DANGER = "#F87171";
const C_DARK_INK = "#041612";
const C_EMERALD_SOFT = "rgba(34, 211, 122, 0.14)";
const C_EMERALD_STROKE = "rgba(34, 211, 122, 0.50)";
const C_CYAN_SOFT = "rgba(56, 189, 248, 0.15)";
const C_CYAN_STROKE = "rgba(56, 189, 248, 0.48)";
const C_GREY_SOFT = "rgba(125, 138, 144, 0.15)";
const C_GREY_STROKE = "rgba(125, 138, 144, 0.44)";
const C_DANGER_SOFT = "rgba(248, 113, 113, 0.16)";

const TAP_GESTURE_OPTIONS: Array<{ id: SyncedSettings["tap1Action"]; label: string }> = [
  { id: "media_play_pause", label: "Media Play / Pause" },
  { id: "media_next", label: "Media Next Track" },
  { id: "media_prev", label: "Media Previous Track" },
  { id: "read_status", label: "Speak Ring Battery & Steps" },
  { id: "tasker_only", label: "Tasker Intent Only" },
  { id: "none", label: "Disabled" },
];

const OUTPUT_OPTIONS: Array<{ id: SyncedSettings["outputPolicy"]; label: string }> = [
  { id: "earbuds", label: "Earbuds Only" },
  { id: "always", label: "Always (Earbuds, Speaker fallback)" },
  { id: "never", label: "Never (Silent)" },
];

const TTS_OPTIONS: Array<{ id: SyncedSettings["paseoTtsMode"]; label: string }> = [
  { id: "phone_neural", label: "Phone Neural TTS (IT / EN, fast)" },
  { id: "paseo_server", label: "Paseo Mac TTS (Kokoro)" },
];

const LANG_OPTIONS: Array<{ id: SyncedSettings["voiceLanguage"]; label: string }> = [
  { id: "auto", label: "Auto (IT / EN)" },
  { id: "it", label: "Italiano" },
  { id: "en", label: "English" },
];

const DEFAULT_GEM_MODELS = [
  { id: "auto", title: "Auto", description: "Adapts to your needs" },
];

const GEM_THINKING_OPTIONS = [
  { id: "high", label: "High" },
  { id: "medium", label: "Medium" },
  { id: "low", label: "Low" },
];

function formatGeminiModelTitle(rawTitle: string, fallbackDesc?: string): string {
  const t = rawTitle.trim();
  const d = (fallbackDesc ?? "").trim();
  const cand =
    t && !/^\d+$/.test(t)
      ? t
      : /adapts/i.test(d)
        ? "Auto"
        : d && d.length <= 24 && !d.includes(" ")
          ? d
          : "Auto";
  if (/^(gemini\s+)?auto$/i.test(cand)) return "Auto";
  if (/^gemini\b/i.test(cand)) return cand;
  return `Gemini ${cand}`;
}

function normalizeGemThinking(raw?: string): "high" | "medium" | "low" {
  const v = (raw ?? "").trim().toLowerCase();
  if (v === "low" || v === "standard") return "low";
  if (v === "medium") return "medium";
  return "high";
}

const DEFAULT_THINKING_OPTIONS = [
  { id: "auto", label: "Auto" },
  { id: "low", label: "Low" },
  { id: "medium", label: "Medium" },
  { id: "high", label: "High" },
  { id: "xhigh", label: "Extra High" },
];

const INTERVAL_OPTIONS = [0, 15, 30, 60, 120, 240];
const AUTO_ARCHIVE_OPTIONS = [0, 5, 15, 30, 60, 120, 360, 720, 1440];
const IDLE_ACTION_OPTIONS: Array<{ id: SyncedSettings["paseoAutoArchiveAction"]; label: string }> = [
  { id: "archive", label: "Archive chat" },
  { id: "delete", label: "Delete chat permanently" },
];

function formatAutoArchive(mins: number): string {
  if (mins <= 0) return "Never (Off)";
  if (mins < 60) return `After ${mins} min idle`;
  if (mins % 60 === 0) {
    const h = mins / 60;
    return `After ${h} ${h === 1 ? "hour" : "hours"} idle`;
  }
  return `After ${mins} min idle`;
}

const PLATFORM_META: Record<VoicePlatformId, { label: string; subtitle: string }> = {
  paseo: { label: "Paseo Relay", subtitle: "Mac agents + native tools via E2EE" },
  gemini_assistant: { label: "Gemini Assistant", subtitle: "Native Gem CLI protocol + Phone Neural STT & TTS" },
};

const MIC_META: Record<MicSourceId, { label: string; detail: string }> = {
  ring: { label: "Smart Ring Mic", detail: "SR116 onboard mic (auto-falls back if blocked)" },
  earbuds: { label: "Earbuds Mic", detail: "Bluetooth / wired headset (only if mic detected)" },
  phone: { label: "Phone Mic", detail: "Built-in phone microphone" },
};

function formatInterval(mins: number): string {
  if (mins <= 0) return "Manual only";
  if (mins < 60) return `Every ${mins}m`;
  if (mins % 60 === 0) return `Every ${mins / 60}h`;
  return `Every ${mins}m`;
}

function formatIntervalWithNext(metric: HealthMetricId, mins: number, nextAutoAt?: number): string {
  const base = formatInterval(mins);
  if (metric !== "vitals" || mins <= 0 || !nextAutoAt || nextAutoAt <= Date.now()) return base;
  return `${base} · Next ${formatTime(nextAutoAt)}`;
}

const MONTHS = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

function formatTime(ts: number): string {
  const d = new Date(ts);
  return `${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}

function formatLogTimestamp(ts: number): string {
  const d = new Date(ts);
  const now = new Date();
  const sameDay =
    d.getFullYear() === now.getFullYear() && d.getMonth() === now.getMonth() && d.getDate() === now.getDate();
  return sameDay ? `Today ${formatTime(ts)}` : `${MONTHS[d.getMonth()]} ${d.getDate()} ${formatTime(ts)}`;
}

function moveItem<T>(list: T[], index: number, delta: -1 | 1): T[] {
  const target = index + delta;
  if (target < 0 || target >= list.length) return list;
  const copy = [...list];
  const [item] = copy.splice(index, 1);
  if (item !== undefined) copy.splice(target, 0, item);
  return copy;
}

function normalizePriority<T extends string>(arr: T[] | undefined, defaults: T[]): T[] {
  const out: T[] = [];
  for (const item of arr ?? []) {
    if (defaults.includes(item) && !out.includes(item)) out.push(item);
  }
  for (const item of defaults) {
    if (!out.includes(item)) out.push(item);
  }
  return out;
}

interface VitalPoint {
  timestamp: number;
  avg: number;
  min: number;
  max: number;
  manual: boolean;
}

interface RangeBucket {
  label: string;
  min: number;
  max: number;
  avg: number;
}

function localDayKey(ts: number): string {
  const d = new Date(ts);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
}

interface DayHrSummary {
  dayKey: string;
  count: number;
  min: number;
  avg: number;
  max: number;
}

function computeDayHrSummary(points: VitalPoint[]): DayHrSummary | null {
  if (!points.length) return null;
  const sorted = [...points].sort((a, b) => a.timestamp - b.timestamp);
  const latestDay = localDayKey(sorted[sorted.length - 1]!.timestamp);
  const sameDay = sorted.filter((p) => localDayKey(p.timestamp) === latestDay);
  if (!sameDay.length) return null;
  return {
    dayKey: latestDay,
    count: sameDay.length,
    min: Math.min(...sameDay.map((p) => p.min)),
    avg: Math.round(sameDay.reduce((acc, p) => acc + p.avg, 0) / sameDay.length),
    max: Math.max(...sameDay.map((p) => p.max)),
  };
}

function buildRangeBuckets(points: VitalPoint[]): RangeBucket[] {
  if (!points.length) return [];
  const sorted = [...points].sort((a, b) => a.timestamp - b.timestamp);
  const grouped = new Map<string, VitalPoint[]>();
  for (const pt of sorted) {
    const d = new Date(pt.timestamp);
    const key = `${String(d.getMonth() + 1).padStart(2, "0")}/${String(d.getDate()).padStart(2, "0")} ${String(d.getHours()).padStart(2, "0")}`;
    const list = grouped.get(key);
    if (list) list.push(pt);
    else grouped.set(key, [pt]);
  }
  return Array.from(grouped.entries())
    .slice(-14)
    .map(([k, vals]) => ({
      label: `${k.slice(-2)}h`,
      min: Math.min(...vals.map((v) => v.min)),
      max: Math.max(...vals.map((v) => v.max)),
      avg: vals.reduce((acc, v) => acc + v.avg, 0) / vals.length,
    }));
}

/** Pure React Native Saturn Orb hero matching Ringly Android's SaturnRingView 1-to-1. */
function SaturnOrbHero({
  connected,
  battery,
}: {
  connected: boolean;
  battery: number | undefined;
}) {
  const label = connected ? (battery !== undefined ? `${battery}%` : "ON") : "OFF";
  return (
    <View
      style={{
        height: 176,
        width: "100%",
        alignItems: "center",
        justifyContent: "center",
      }}
    >
      {/* Ambient emerald-teal nebula glow */}
      <View
        style={{
          position: "absolute",
          width: 164,
          height: 164,
          borderRadius: 999,
          backgroundColor: connected ? "rgba(20, 184, 166, 0.12)" : "rgba(51, 78, 74, 0.14)",
        }}
      />
      {/* Outer telemetry halo ring */}
      <View
        style={{
          position: "absolute",
          width: 126,
          height: 126,
          borderRadius: 999,
          borderWidth: 5,
          borderColor: connected ? C_TEAL : "#132A27",
          borderTopColor: connected ? C_EMERALD : "#132A27",
          borderRightColor: connected ? C_CYAN : "#132A27",
          borderLeftColor: connected ? "#10B981" : "#132A27",
        }}
      />
      {/* Tilted Saturn ring back */}
      <View
        style={{
          position: "absolute",
          width: 184,
          height: 184,
          borderRadius: 999,
          borderWidth: 8,
          borderColor: "rgba(56, 189, 248, 0.30)",
          transform: [{ rotate: "-21deg" }, { scaleY: 0.23 }],
        }}
      />
      {/* Central Saturn planet sphere with deep pine-teal inner highlight */}
      <View
        style={{
          width: 82,
          height: 82,
          borderRadius: 999,
          backgroundColor: "#0C2122",
          borderWidth: 1.5,
          borderColor: connected ? "rgba(45, 212, 191, 0.50)" : "rgba(125, 138, 144, 0.32)",
          alignItems: "center",
          justifyContent: "center",
          overflow: "hidden",
        }}
      >
        <View
          style={{
            position: "absolute",
            top: -12,
            left: -12,
            width: 58,
            height: 58,
            borderRadius: 999,
            backgroundColor: "rgba(45, 212, 191, 0.18)",
          }}
        />
        <Text
          style={{
            color: C_TEXT,
            fontSize: 22,
            fontWeight: "800",
            letterSpacing: 0.3,
          }}
        >
          {label}
        </Text>
      </View>
      {/* Tilted Saturn ring front luminous band */}
      <View
        style={{
          position: "absolute",
          width: 186,
          height: 186,
          borderRadius: 999,
          borderWidth: 9,
          borderColor: "transparent",
          borderBottomColor: C_EMERALD,
          borderRightColor: C_CYAN,
          transform: [{ rotate: "-21deg" }, { scaleY: 0.23 }],
        }}
      />
    </View>
  );
}

/** Compact Saturn picker row identical to MainActivity.makePickerRow. */
function PickerRow({
  label,
  value,
  onPress,
}: {
  label: string;
  value: string;
  onPress: () => void;
}) {
  return (
    <Pressable
      onPress={onPress}
      style={({ pressed }) => ({
        flexDirection: "row",
        alignItems: "center",
        paddingHorizontal: 14,
        paddingVertical: 11,
        borderRadius: 13,
        backgroundColor: C_SURFACE,
        borderWidth: 1,
        borderColor: C_SURFACE_BORDER,
        opacity: pressed ? 0.82 : 1,
      })}
    >
      <View style={{ flex: 1, paddingRight: 8 }}>
        <Text style={{ color: C_MUTED, fontSize: 11.5 }} numberOfLines={1}>
          {label}
        </Text>
        <Text
          style={{ color: C_EMERALD, fontSize: 14, fontWeight: "700", marginTop: 2 }}
          numberOfLines={1}
        >
          {value}
        </Text>
      </View>
      <Text style={{ color: C_CYAN, fontSize: 20, fontWeight: "600" }}>›</Text>
    </Pressable>
  );
}

function SectionLabel({ text }: { text: string }) {
  return (
    <Text
      style={{
        color: C_CYAN,
        fontSize: 11,
        fontWeight: "700",
        letterSpacing: 1.0,
        marginBottom: 6,
      }}
    >
      {text}
    </Text>
  );
}

function StatusPill({ text, active }: { text: string; active: boolean }) {
  return (
    <View
      style={{
        paddingHorizontal: 9,
        paddingVertical: 4,
        borderRadius: 99,
        backgroundColor: active ? C_EMERALD_SOFT : C_GREY_SOFT,
        borderWidth: 1,
        borderColor: active ? C_EMERALD_STROKE : C_GREY_STROKE,
      }}
    >
      <Text
        style={{
          color: active ? C_EMERALD : C_GREY_OFF,
          fontSize: 11,
          fontWeight: "700",
        }}
        numberOfLines={1}
      >
        {text}
      </Text>
    </View>
  );
}

function SmallMoveButton({
  symbol,
  enabled,
  onPress,
}: {
  symbol: string;
  enabled: boolean;
  onPress: () => void;
}) {
  return (
    <Pressable
      disabled={!enabled}
      onPress={onPress}
      style={({ pressed }) => ({
        paddingHorizontal: 10,
        paddingVertical: 6,
        borderRadius: 9,
        backgroundColor: C_SURFACE,
        borderWidth: 1,
        borderColor: C_SURFACE_BORDER,
        opacity: !enabled ? 0.35 : pressed ? 0.78 : 1,
      })}
    >
      <Text style={{ color: enabled ? C_TEXT : C_GREY_OFF, fontSize: 13.5, fontWeight: "700" }}>
        {symbol}
      </Text>
    </Pressable>
  );
}

export function createRinglyScreen(
  _playAudio: (source: { base64: string; mimeType: string }) => Promise<void>,
) {
  return function RinglyScreen({ layout }: PluginScreenProps) {
    const queryClient = useQueryClient();
    const fetchStatus = useRpc(ringlyStatusRpc);
    const fetchProviders = useRpc(ringlyProvidersListRpc);
    const updateSettingsRpc = useRpc(ringlySettingsUpdateRpc);
    const sendCommandRpc = useRpc(ringlyCommandRpc);

    // Identical 3-tab dock: Platforms (left) | Orbit (middle, default) | Settings (right)
    const [activeTab, setActiveTab] = useState<TabId>("orbit");
    const [selectedMetric, setSelectedMetric] = useState<HealthMetricId | null>(null);
    const [vitalsChartMode, setVitalsChartMode] = useState<"hr" | "spo2">("hr");
    const [picker, setPicker] = useState<PickerModalState>(null);
    const [providerFilter, setProviderFilter] = useState<string>("all");
    const [modelSearch, setModelSearch] = useState<string>("");
    const [findingLocal, setFindingLocal] = useState<boolean | null>(null);
    const [optimisticMeasuring, setOptimisticMeasuring] = useState<Record<HealthMetricId, boolean>>({
      vitals: false,
      steps: false,
      sleep: false,
    });
    const [optimisticVitalsSetAt, setOptimisticVitalsSetAt] = useState<number>(0);
    const [toastText, setToastText] = useState<string | null>(null);

    const showToast = (msg: string) => {
      setToastText(msg);
      setTimeout(() => setToastText((cur) => (cur === msg ? null : cur)), 2800);
    };

    const statusQuery = useQuery({
      queryKey: ["ringly", "status"],
      queryFn: () => fetchStatus({}),
      refetchInterval: (query) => {
        const d = query.state.data?.device;
        return d?.measuringHr || d?.measuringSpo2 ? 2_000 : 4_000;
      },
    });

    const providersQuery = useQuery({
      queryKey: ["ringly", "providers"],
      queryFn: () => fetchProviders({}),
      staleTime: 60_000,
    });

    useSubscription(ringlyEventsSub, {}, (event) => {
      if (event.type === "settings_synced") {
        // Apply incoming 2-way setting updates immediately in 0ms without waiting for status refetch.
        queryClient.setQueryData(
          ["ringly", "status"],
          (prev: typeof statusQuery.data) =>
            prev ? { ...prev, syncedSettings: event.settings } : prev,
        );
      } else if (event.type === "health_synced" || event.type === "settings_changed") {
        setFindingLocal(null);
        if (event.type === "health_synced" && Date.now() - optimisticVitalsSetAt > 3_500) {
          setOptimisticMeasuring((s) => (s.vitals ? { ...s, vitals: false } : s));
        }
        void queryClient.invalidateQueries({ queryKey: ["ringly", "status"] });
      }
    });

    const settingsMutation = useMutation({
      mutationFn: async (patch: Partial<SyncedSettings>) => {
        return updateSettingsRpc({ patch, source: "paseo", updatedAt: Date.now() });
      },
      onMutate(patch) {
        queryClient.setQueryData(
          ["ringly", "status"],
          (prev: typeof statusQuery.data) =>
            prev ? { ...prev, syncedSettings: { ...prev.syncedSettings, ...patch } } : prev,
        );
      },
      onSuccess(res) {
        queryClient.setQueryData(
          ["ringly", "status"],
          (prev: typeof statusQuery.data) =>
            prev ? { ...prev, syncedSettings: res.settings } : prev,
        );
      },
    });

    const commandMutation = useMutation({
      mutationFn: async (
        command:
          | "sync_health"
          | "find_ring"
          | "stop_find_ring"
          | "measure_vitals"
          | "measure_hr"
          | "measure_spo2"
          | "reconnect_ring"
          | "disconnect_ring"
          | "export_health_connect"
          | "test_gemini_assistant"
          | "new_gem_chat",
      ) => {
        await sendCommandRpc({ command });
        return command;
      },
      onSuccess(cmd) {
        if (cmd === "find_ring") setFindingLocal(true);
        if (cmd === "stop_find_ring") setFindingLocal(false);
        if (cmd === "measure_vitals" || cmd === "measure_hr" || cmd === "measure_spo2") {
          setOptimisticVitalsSetAt(Date.now());
          setOptimisticMeasuring((s) => ({ ...s, vitals: true }));
          setTimeout(() => setOptimisticMeasuring((s) => ({ ...s, vitals: false })), 6_000);
        }
        if (cmd === "sync_health") {
          setOptimisticMeasuring((s) => ({ ...s, steps: true, sleep: true }));
          setTimeout(() => setOptimisticMeasuring((s) => ({ ...s, steps: false, sleep: false })), 6_000);
        }
        const labels: Record<string, string> = {
          sync_health: "Measuring...",
          find_ring: "Ring LED beeping — tap Stop when found",
          stop_find_ring: "Stopped Find Ring",
          measure_vitals: "Measuring...",
          measure_hr: "Measuring...",
          measure_spo2: "Measuring...",
          reconnect_ring: "Connecting to SR116…",
          disconnect_ring: "Disconnected ring",
          export_health_connect: "Exporting vitals to Health Connect…",
          test_gemini_assistant: "Verifying Gemini Assistant session on phone…",
          new_gem_chat: "Deleting old chat & starting fresh Gemini session…",
        };
        showToast(labels[cmd] ?? "Sent to Ringly Android");
      },
    });

    const synced = statusQuery.data?.syncedSettings ?? DEFAULT_SYNCED_SETTINGS;
    const data = statusQuery.data;
    const health = data?.health;
    const device = data?.device;
    const isRingConnected = Boolean(device?.connected);
    const isPaseoConnected = !statusQuery.isError && Boolean(data);
    const isBudsConnected = Boolean(device?.earbudsConnected);
    const isBudsHasMic = Boolean(device?.earbudsHasMic);
    const isLogsGranted = Boolean(device?.readLogsGranted);
    const isBatteryUnrestricted = Boolean(device?.batteryUnrestricted);
    const isAutostartConfigured = Boolean(device?.autostartConfigured);
    const isCompanionBound = Boolean(device?.companionBound);
    const isFinding = findingLocal ?? Boolean(device?.findingRing);

    const measuringVitals = Boolean(device?.measuringHr || device?.measuringSpo2) || optimisticMeasuring.vitals;
    const vitalsStatusText = device?.vitalsStatusText ?? "";
    const nextVitalsAutoAt = device?.nextVitalsAutoAt ?? 0;
    const syncingSteps = Boolean(device?.syncingSteps) || optimisticMeasuring.steps;
    const syncingSleep = Boolean(device?.syncingSleep) || optimisticMeasuring.sleep;

    const allModels = providersQuery.data?.models ?? [];
    const allAccounts = providersQuery.data?.accounts ?? [];
    const allProjects = useMemo(() => {
      const list = providersQuery.data?.projects ?? [];
      return list.length ? list : [{ id: "root", name: "/", path: "/" }];
    }, [providersQuery.data?.projects]);
    const effectiveProviderRoot = useMemo(() => {
      const target = synced.paseoModel === "auto" ? providersQuery.data?.defaultProvider ?? "" : synced.paseoModel;
      return target.trim().split("/")[0]?.toLowerCase() ?? "";
    }, [synced.paseoModel, providersQuery.data?.defaultProvider]);
    const supportsAccountSelection =
      effectiveProviderRoot === "antigravity" ||
      effectiveProviderRoot === "antigravitly" ||
      effectiveProviderRoot === "gemini";

    const platformOrder = useMemo(
      () =>
        normalizePriority<VoicePlatformId>(synced.platformPriority as VoicePlatformId[], [
          "paseo",
          "gemini_assistant",
        ]),
      [synced.platformPriority],
    );

    const micOrder = useMemo(
      () => normalizePriority<MicSourceId>(synced.micInputOrder as MicSourceId[], ["ring", "earbuds", "phone"]),
      [synced.micInputOrder],
    );

    const providerNames = useMemo(() => {
      const unique = new Set<string>();
      for (const m of allModels) {
        if (m.provider && m.provider !== "auto") unique.add(m.provider);
      }
      return ["all", ...Array.from(unique)];
    }, [allModels]);

    const filteredModels = useMemo(() => {
      const q = modelSearch.trim().toLowerCase();
      return allModels.filter((m) => {
        if (providerFilter !== "all" && m.id !== "auto" && m.provider !== providerFilter) return false;
        if (!q) return true;
        return (
          m.label.toLowerCase().includes(q) ||
          m.id.toLowerCase().includes(q) ||
          m.provider.toLowerCase().includes(q)
        );
      });
    }, [allModels, providerFilter, modelSearch]);

    const allGemModels = useMemo(() => {
      const live = device?.gemAvailableModels ?? [];
      if (live.length === 0) return DEFAULT_GEM_MODELS;
      const named: Array<{ id: string; title: string; description: string }> = [];
      let autoEntry: { id: string; title: string; description: string } | null = null;
      const seenTitles = new Set<string>();
      for (const m of live) {
        const title = formatGeminiModelTitle(m.title, m.description);
        const key = title.toLowerCase();
        if (seenTitles.has(key)) continue;
        seenTitles.add(key);
        const rec = { id: m.id, title, description: (m.description ?? "").trim() || title };
        if (key === "auto") autoEntry = rec;
        else named.push(rec);
      }
      return [...named, autoEntry ?? { id: "auto", title: "Auto", description: "Adapts to your needs" }];
    }, [device?.gemAvailableModels]);

    const filteredGemModels = useMemo(() => {
      const q = modelSearch.trim().toLowerCase();
      if (!q) return allGemModels;
      return allGemModels.filter(
        (m) =>
          m.title.toLowerCase().includes(q) ||
          m.id.toLowerCase().includes(q) ||
          m.description.toLowerCase().includes(q),
      );
    }, [allGemModels, modelSearch]);

    const selectedModelEntry = useMemo(
      () => allModels.find((m) => m.id === synced.paseoModel) ?? allModels[0],
      [allModels, synced.paseoModel],
    );

    const thinkingOptions = useMemo(() => {
      const opts = selectedModelEntry?.thinkingOptions;
      if (!opts || opts.length === 0) return DEFAULT_THINKING_OPTIONS;
      return opts.some((o) => o.id === "auto") ? opts : [{ id: "auto", label: "Auto" }, ...opts];
    }, [selectedModelEntry]);

    const patchSettings = (patch: Partial<SyncedSettings>) => {
      settingsMutation.mutate(patch);
    };

    const isMetricMeasuring = (m: HealthMetricId): boolean => {
      if (m === "vitals") return measuringVitals;
      if (m === "steps") return syncingSteps;
      return syncingSleep;
    };

    const cardStyle = {
      backgroundColor: C_CARD,
      borderColor: C_CARD_BORDER,
      borderWidth: 1,
      borderRadius: 18,
      paddingHorizontal: 16,
      paddingTop: 15,
      paddingBottom: 16,
      marginTop: 12,
    } as const;

    const langLabel = LANG_OPTIONS.find((l) => l.id === synced.voiceLanguage)?.label ?? "Auto (IT / EN)";
    const outputLabel = OUTPUT_OPTIONS.find((o) => o.id === synced.outputPolicy)?.label ?? "Earbuds Only";
    const ttsLabel = TTS_OPTIONS.find((t) => t.id === synced.paseoTtsMode)?.label ?? "Phone Neural TTS (IT / EN, fast)";
    const paseoModelLabel =
      allModels.find((m) => m.id === synced.paseoModel)?.label ??
      (synced.paseoModel === "auto" ? "Auto (Paseo default)" : synced.paseoModel);
    const defaultAccountObj =
      effectiveProviderRoot === "antigravity"
        ? allAccounts.find((a) => a.isDefaultAgy) ?? allAccounts[0]
        : allAccounts.find((a) => a.isDefaultWeb) ?? allAccounts[0];
    const selectedAccountObj = allAccounts.find((a) => a.id === synced.paseoAccountId);
    const accountDisplay = (a?: { email?: string; label: string }) => (a ? a.email || a.label : "");
    const paseoAccountLabel = selectedAccountObj
      ? accountDisplay(selectedAccountObj)
      : defaultAccountObj
        ? `Auto (${accountDisplay(defaultAccountObj)})`
        : "Auto";
    const selectedProjectObj = allProjects.find((p) => p.path === synced.paseoProjectPath);
    const paseoProjectLabel = selectedProjectObj
      ? selectedProjectObj.name === selectedProjectObj.path
        ? selectedProjectObj.path
        : `${selectedProjectObj.name} (${selectedProjectObj.path})`
      : synced.paseoProjectPath || "/";
    const paseoAutoArchiveLabel = formatAutoArchive(synced.paseoAutoArchiveMin);
    const paseoIdleActionLabel =
      IDLE_ACTION_OPTIONS.find((o) => o.id === synced.paseoAutoArchiveAction)?.label ?? "Archive chat";
    const paseoThinkingLabel =
      thinkingOptions.find((t) => t.id === synced.paseoThinkingLevel)?.label ?? synced.paseoThinkingLevel;
    const gemAccountCount = device?.gemAccountCount ?? 0;
    const gemAccountLabel = device?.gemActiveEmail
      ? device.gemActiveEmail
      : gemAccountCount > 0
        ? `${gemAccountCount} signed in on phone`
        : "Not signed in on phone";
    const gemModelObj = allGemModels.find(
      (m) =>
        m.id.toLowerCase() === synced.gemModel.toLowerCase() ||
        m.title.toLowerCase() === synced.gemModel.toLowerCase(),
    );
    const gemModelLabel = gemModelObj?.title ?? device?.gemModelLabel ?? (synced.gemModel === "auto" ? "Auto" : synced.gemModel);
    const normalizedGemThinking = normalizeGemThinking(synced.gemThinkingLevel);
    const gemThinkingLabel =
      GEM_THINKING_OPTIONS.find((t) => t.id === normalizedGemThinking)?.label ?? "High";
    const gemIdleResetLabel =
      synced.gemIdleResetMin <= 0 ? "Never (keep same chat)" : `${formatAutoArchive(synced.gemIdleResetMin)} (auto-delete)`;
    const gemSkillsCount = device?.gemSkillsCount ?? 0;
    const gemMcpCount = device?.gemMcpCount ?? 0;
    const hasGemAccounts = gemAccountCount > 0;

    const dayHrSummary = useMemo(() => {
      const pts: VitalPoint[] = (health?.recentHeartRate ?? []).map((p) => ({
        timestamp: p.timestamp,
        avg: Math.round(p.bpm),
        min: Math.round(p.min ?? p.bpm),
        max: Math.round(p.max ?? p.bpm),
        manual: Boolean(p.manual),
      }));
      return computeDayHrSummary(pts);
    }, [health?.recentHeartRate]);

    const gestureLabel = (id: SyncedSettings["tap1Action"]) =>
      TAP_GESTURE_OPTIONS.find((g) => g.id === id)?.label ?? id;

    // --- Health Detail Overlay (1-to-1 with MainActivity.showHealthDetailDialog) ---
    const renderHealthDetailOverlay = () => {
      if (!selectedMetric) return null;
      const titleMap: Record<HealthMetricId, string> = {
        vitals: "Vitals",
        steps: "Daily Steps",
        sleep: "Sleep Tracker",
      };
      const measureBtnMap: Record<HealthMetricId, string> = {
        vitals: "Measure Now",
        steps: "Sync Steps Now",
        sleep: "Sync Sleep Data Now",
      };
      const unifiedInterval = synced.vitalsIntervalMin ?? synced.hrIntervalMin ?? 60;
      const currentInterval = selectedMetric === "vitals" ? unifiedInterval : synced.stepsSyncIntervalMin;
      const activeMeasuring = isMetricMeasuring(selectedMetric);

      const hrPoints: VitalPoint[] = (health?.recentHeartRate ?? []).map((p) => ({
        timestamp: p.timestamp,
        avg: Math.round(p.bpm),
        min: Math.round(p.min ?? p.bpm),
        max: Math.round(p.max ?? p.bpm),
        manual: Boolean(p.manual),
      }));
      const spo2Points: VitalPoint[] = (health?.recentSpo2 ?? []).map((p) => ({
        timestamp: p.timestamp,
        avg: Math.round(p.percent),
        min: Math.round(p.min ?? p.percent),
        max: Math.round(p.max ?? p.percent),
        manual: Boolean(p.manual),
      }));
      const combinedVitals = health?.recentVitals ?? [];
      const latestCombined =
        health?.latestVitals ?? (combinedVitals.length ? combinedVitals[combinedVitals.length - 1]! : null);
      const stepDays = health?.dailySteps ?? [];
      const sleepDays = health?.dailySleep ?? [];

      const activeRangePoints = vitalsChartMode === "hr" ? hrPoints : spo2Points;
      const rangeBuckets = selectedMetric === "vitals" ? buildRangeBuckets(activeRangePoints) : [];
      const chartMin = rangeBuckets.length ? Math.floor(Math.min(...rangeBuckets.map((b) => b.min)) - 6) : 0;
      const chartMax = rangeBuckets.length ? Math.ceil(Math.max(...rangeBuckets.map((b) => b.max)) + 6) : 100;
      const chartSpan = Math.max(1, chartMax - chartMin);

      const latestSteps = stepDays.length ? stepDays[stepDays.length - 1] : null;
      const maxSteps = Math.max(1000, ...stepDays.map((d) => d.steps));
      const latestSleep = sleepDays.length ? sleepDays[sleepDays.length - 1] : null;
      const maxSleepMin = Math.max(
        60,
        ...sleepDays.map((s) => (s.deepMinutes ?? 0) + (s.lightMinutes ?? 0) + (s.remMinutes ?? 0) + (s.awakeMinutes ?? 0)),
      );

      return (
        <View
          style={{
            position: "absolute",
            top: 0,
            right: 0,
            bottom: 0,
            left: 0,
            backgroundColor: "rgba(3, 8, 8, 0.84)",
            justifyContent: "center",
            alignItems: "center",
            padding: 14,
          }}
        >
          <View
            style={{
              width: "100%",
              maxWidth: 680,
              maxHeight: "90%",
              backgroundColor: C_CARD,
              borderColor: C_TEAL_BORDER,
              borderWidth: 1,
              borderRadius: 22,
              padding: 18,
            }}
          >
            <ScrollView showsVerticalScrollIndicator={false}>
              {/* Header */}
              <View style={{ flexDirection: "row", alignItems: "center", justifyContent: "space-between" }}>
                <Text style={{ color: C_TEXT, fontSize: 20, fontWeight: "700" }}>
                  {titleMap[selectedMetric]}
                </Text>
                <Pressable
                  onPress={() => setSelectedMetric(null)}
                  style={({ pressed }) => ({
                    paddingHorizontal: 14,
                    paddingVertical: 7,
                    borderRadius: 12,
                    backgroundColor: C_SURFACE,
                    borderWidth: 1,
                    borderColor: C_SURFACE_BORDER,
                    opacity: pressed ? 0.78 : 1,
                  })}
                >
                  <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600" }}>Close</Text>
                </Pressable>
              </View>

              {/* Unified Vitals KPI Row — Daily HR Min / Avg / Max + latest Oxy matching Android 1-to-1 */}
              {selectedMetric === "vitals" && (
                <View style={{ marginTop: 10 }}>
                  {(dayHrSummary || latestCombined) && (
                    <Text
                      style={{
                        color: C_MUTED,
                        fontSize: 10.5,
                        fontWeight: "700",
                        letterSpacing: 0.6,
                        marginBottom: 6,
                      }}
                    >
                      {dayHrSummary?.dayKey === localDayKey(Date.now()) ? "TODAY" : (dayHrSummary?.dayKey ?? "LATEST")}
                      {dayHrSummary && dayHrSummary.count > 1 ? ` (${dayHrSummary.count})` : ""}
                      {latestCombined
                        ? ` · Latest ${formatLogTimestamp(latestCombined.timestamp)}${latestCombined.manual ? " · Manual" : " · Auto"}`
                        : ""}
                    </Text>
                  )}
                  <View style={{ flexDirection: "row", gap: 6 }}>
                    {[
                      {
                        k: "MIN",
                        v:
                          dayHrSummary !== null
                            ? `${dayHrSummary.min}`
                            : latestCombined?.hrMin !== undefined
                              ? `${latestCombined.hrMin}`
                              : "--",
                        c: C_CYAN,
                      },
                      {
                        k: "AVG",
                        v:
                          dayHrSummary !== null
                            ? `${dayHrSummary.avg}`
                            : latestCombined?.hrAvg !== undefined
                              ? `${latestCombined.hrAvg}`
                              : "--",
                        c: C_EMERALD,
                      },
                      {
                        k: "MAX",
                        v:
                          dayHrSummary !== null
                            ? `${dayHrSummary.max}`
                            : latestCombined?.hrMax !== undefined
                              ? `${latestCombined.hrMax}`
                              : "--",
                        c: C_ICE_BLUE,
                      },
                      {
                        k: "OXY",
                        v:
                          (latestCombined?.spo2 ?? health?.latestSpo2?.percent) !== undefined
                            ? `${Math.round(latestCombined?.spo2 ?? health?.latestSpo2?.percent ?? 0)}%`
                            : "--",
                        c: C_TEAL_BRIGHT,
                      },
                    ].map((item) => (
                      <View
                        key={item.k}
                        style={{
                          flex: 1,
                          backgroundColor: C_SURFACE,
                          borderColor: C_SURFACE_BORDER,
                          borderWidth: 1,
                          borderRadius: 12,
                          paddingVertical: 9,
                          paddingHorizontal: 6,
                          alignItems: "center",
                        }}
                      >
                        <Text style={{ color: C_MUTED, fontSize: 10.5, fontWeight: "700" }}>{item.k}</Text>
                        <Text style={{ color: item.c, fontSize: 14.5, fontWeight: "700", marginTop: 2 }}>
                          {item.v}
                        </Text>
                      </View>
                    ))}
                  </View>

                  <View style={{ flexDirection: "row", gap: 8, marginTop: 10 }}>
                    {(
                      [
                        { id: "hr", label: "Heart Rate (bpm)", accent: C_EMERALD },
                        { id: "spo2", label: "Oxygen (SpO2 %)", accent: C_TEAL_BRIGHT },
                      ] as const
                    ).map((opt) => {
                      const sel = vitalsChartMode === opt.id;
                      return (
                        <Pressable
                          key={opt.id}
                          onPress={() => setVitalsChartMode(opt.id)}
                          style={({ pressed }) => ({
                            paddingHorizontal: 11,
                            paddingVertical: 5,
                            borderRadius: 99,
                            backgroundColor: sel ? C_EMERALD_SOFT : C_SURFACE,
                            borderWidth: 1,
                            borderColor: sel ? opt.accent : C_SURFACE_BORDER,
                            opacity: pressed ? 0.8 : 1,
                          })}
                        >
                          <Text style={{ color: sel ? opt.accent : C_MUTED, fontSize: 11.5, fontWeight: "700" }}>
                            {opt.label}
                          </Text>
                        </Pressable>
                      );
                    })}
                  </View>
                </View>
              )}

              {selectedMetric === "steps" && (
                <View style={{ flexDirection: "row", gap: 6, marginTop: 12 }}>
                  {[
                    { k: "STEPS", v: latestSteps ? `${latestSteps.steps}` : "--", c: C_EMERALD },
                    { k: "KCAL", v: latestSteps?.calories !== undefined ? `${latestSteps.calories}` : "--", c: C_CYAN },
                    {
                      k: "DIST",
                      v: latestSteps?.distanceMeters !== undefined ? `${latestSteps.distanceMeters} m` : "--",
                      c: C_ICE_BLUE,
                    },
                  ].map((item) => (
                    <View
                      key={item.k}
                      style={{
                        flex: 1,
                        backgroundColor: C_SURFACE,
                        borderColor: C_SURFACE_BORDER,
                        borderWidth: 1,
                        borderRadius: 12,
                        paddingVertical: 9,
                        paddingHorizontal: 8,
                        alignItems: "center",
                      }}
                    >
                      <Text style={{ color: C_MUTED, fontSize: 10.5, fontWeight: "700" }}>{item.k}</Text>
                      <Text style={{ color: item.c, fontSize: 14.5, fontWeight: "700", marginTop: 2 }}>
                        {item.v}
                      </Text>
                    </View>
                  ))}
                </View>
              )}

              {selectedMetric === "sleep" && (
                <View style={{ flexDirection: "row", gap: 5, marginTop: 12 }}>
                  {[
                    { k: "DEEP", v: `${latestSleep?.deepMinutes ?? 0}m`, c: C_TEAL },
                    { k: "LIGHT", v: `${latestSleep?.lightMinutes ?? 0}m`, c: C_EMERALD },
                    { k: "REM", v: `${latestSleep?.remMinutes ?? 0}m`, c: C_CYAN },
                    { k: "AWAKE", v: `${latestSleep?.awakeMinutes ?? 0}m`, c: C_GREY_OFF },
                  ].map((item) => (
                    <View
                      key={item.k}
                      style={{
                        flex: 1,
                        backgroundColor: C_SURFACE,
                        borderColor: C_SURFACE_BORDER,
                        borderWidth: 1,
                        borderRadius: 12,
                        paddingVertical: 9,
                        paddingHorizontal: 4,
                        alignItems: "center",
                      }}
                    >
                      <Text style={{ color: C_MUTED, fontSize: 10, fontWeight: "700" }}>{item.k}</Text>
                      <Text style={{ color: item.c, fontSize: 13.5, fontWeight: "700", marginTop: 2 }}>
                        {item.v}
                      </Text>
                    </View>
                  ))}
                </View>
              )}

              {/* Chronological Graphical Chart Box */}
              <View
                style={{
                  marginTop: 10,
                  height: 190,
                  backgroundColor: C_INPUT,
                  borderColor: C_CARD_BORDER,
                  borderWidth: 1,
                  borderRadius: 14,
                  paddingHorizontal: 12,
                  paddingTop: 16,
                  paddingBottom: 10,
                  justifyContent: "flex-end",
                }}
              >
                {selectedMetric === "vitals" &&
                  (rangeBuckets.length === 0 ? (
                    <View style={{ flex: 1, alignItems: "center", justifyContent: "center" }}>
                      <Text style={{ color: C_MUTED, fontSize: 13 }}>No measurements recorded yet</Text>
                    </View>
                  ) : (
                    <View style={{ flex: 1, flexDirection: "row", alignItems: "flex-end", gap: 6 }}>
                      {rangeBuckets.map((b, i) => {
                        const plotH = 128;
                        const botPx = Math.max(0, ((b.min - chartMin) / chartSpan) * plotH);
                        const topPx = Math.min(plotH, ((b.max - chartMin) / chartSpan) * plotH);
                        const barH = Math.max(10, topPx - botPx);
                        const avgPx = Math.max(4, Math.min(plotH - 4, ((b.avg - chartMin) / chartSpan) * plotH));
                        return (
                          <View key={`${b.label}-${i}`} style={{ flex: 1, alignItems: "center" }}>
                            <View style={{ height: plotH, width: "100%", alignItems: "center", position: "relative" }}>
                              <View
                                style={{
                                  position: "absolute",
                                  bottom: botPx,
                                  width: 11,
                                  height: barH,
                                  borderRadius: 99,
                                  backgroundColor: C_TEAL,
                                  borderTopWidth: 2,
                                  borderTopColor: C_CYAN,
                                }}
                              />
                              <View
                                style={{
                                  position: "absolute",
                                  bottom: avgPx - 5,
                                  width: 10,
                                  height: 10,
                                  borderRadius: 99,
                                  backgroundColor: C_EMERALD,
                                  borderWidth: 2,
                                  borderColor: C_BG,
                                }}
                              />
                            </View>
                            <Text style={{ color: C_MUTED, fontSize: 10, marginTop: 4 }} numberOfLines={1}>
                              {b.label}
                            </Text>
                          </View>
                        );
                      })}
                    </View>
                  ))}

                {selectedMetric === "steps" &&
                  (stepDays.length === 0 ? (
                    <View style={{ flex: 1, alignItems: "center", justifyContent: "center" }}>
                      <Text style={{ color: C_MUTED, fontSize: 13 }}>No step records yet</Text>
                    </View>
                  ) : (
                    <View style={{ flex: 1, flexDirection: "row", alignItems: "flex-end", gap: 8 }}>
                      {stepDays.slice(-10).map((d) => {
                        const h = Math.max(10, Math.round((d.steps / maxSteps) * 124));
                        return (
                          <View key={d.date} style={{ flex: 1, alignItems: "center" }}>
                            <Text style={{ color: C_TEXT, fontSize: 10, fontWeight: "700", marginBottom: 3 }}>
                              {d.steps}
                            </Text>
                            <View
                              style={{
                                width: 18,
                                height: h,
                                borderRadius: 6,
                                backgroundColor: C_EMERALD,
                                borderTopWidth: 3,
                                borderTopColor: C_CYAN,
                              }}
                            />
                            <Text style={{ color: C_MUTED, fontSize: 10, marginTop: 4 }}>{d.date.slice(-5)}</Text>
                          </View>
                        );
                      })}
                    </View>
                  ))}

                {selectedMetric === "sleep" &&
                  (sleepDays.length === 0 ? (
                    <View style={{ flex: 1, alignItems: "center", justifyContent: "center" }}>
                      <Text style={{ color: C_MUTED, fontSize: 13 }}>No sleep sessions synced yet</Text>
                    </View>
                  ) : (
                    <View style={{ flex: 1, flexDirection: "row", alignItems: "flex-end", gap: 8 }}>
                      {sleepDays.slice(-10).map((s) => {
                        const scale = (m: number) => Math.max(m > 0 ? 4 : 0, Math.round((m / maxSleepMin) * 122));
                        const tot = (s.deepMinutes ?? 0) + (s.lightMinutes ?? 0) + (s.remMinutes ?? 0);
                        return (
                          <View key={s.date} style={{ flex: 1, alignItems: "center" }}>
                            <Text style={{ color: C_TEXT, fontSize: 10, fontWeight: "700", marginBottom: 3 }}>
                              {Math.floor(tot / 60)}h{tot % 60 > 0 ? `${tot % 60}m` : ""}
                            </Text>
                            <View style={{ width: 18, gap: 2, alignItems: "center" }}>
                              {scale(s.awakeMinutes ?? 0) > 0 && (
                                <View
                                  style={{
                                    width: "100%",
                                    height: scale(s.awakeMinutes ?? 0),
                                    borderRadius: 4,
                                    backgroundColor: "#64748B",
                                  }}
                                />
                              )}
                              {scale(s.remMinutes ?? 0) > 0 && (
                                <View
                                  style={{
                                    width: "100%",
                                    height: scale(s.remMinutes ?? 0),
                                    borderRadius: 4,
                                    backgroundColor: C_CYAN,
                                  }}
                                />
                              )}
                              {scale(s.lightMinutes ?? 0) > 0 && (
                                <View
                                  style={{
                                    width: "100%",
                                    height: scale(s.lightMinutes ?? 0),
                                    borderRadius: 4,
                                    backgroundColor: C_EMERALD,
                                  }}
                                />
                              )}
                              {scale(s.deepMinutes ?? 0) > 0 && (
                                <View
                                  style={{
                                    width: "100%",
                                    height: scale(s.deepMinutes ?? 0),
                                    borderRadius: 4,
                                    backgroundColor: C_DEEP_TEAL,
                                  }}
                                />
                              )}
                            </View>
                            <Text style={{ color: C_MUTED, fontSize: 10, marginTop: 4 }}>{s.date.slice(-5)}</Text>
                          </View>
                        );
                      })}
                    </View>
                  ))}
              </View>

              {/* On-Demand Measure Now / Measuring... */}
              <Pressable
                onPress={() => {
                  const cmd = selectedMetric === "vitals" ? "measure_vitals" : "sync_health";
                  commandMutation.mutate(cmd);
                }}
                style={({ pressed }) => ({
                  marginTop: 12,
                  paddingVertical: 12,
                  borderRadius: 13,
                  alignItems: "center",
                  backgroundColor: activeMeasuring ? C_CYAN_SOFT : C_EMERALD,
                  borderWidth: activeMeasuring ? 1 : 0,
                  borderColor: C_CYAN,
                  opacity: pressed ? 0.82 : 1,
                })}
              >
                <Text
                  style={{
                    color: activeMeasuring ? C_CYAN : C_DARK_INK,
                    fontSize: 13.5,
                    fontWeight: "700",
                  }}
                >
                  {activeMeasuring ? "Measuring..." : measureBtnMap[selectedMetric]}
                </Text>
              </Pressable>

              {selectedMetric === "vitals" && Boolean(vitalsStatusText) && (
                <Text
                  style={{
                    color:
                      vitalsStatusText.startsWith("Saved") || vitalsStatusText.startsWith("HR ")
                        ? C_EMERALD
                        : vitalsStatusText.startsWith("No ") || vitalsStatusText.startsWith("Ring not")
                          ? C_GREY_OFF
                          : C_CYAN,
                    fontSize: 11.5,
                    textAlign: "center",
                    marginTop: 6,
                  }}
                >
                  {vitalsStatusText}
                </Text>
              )}

              {/* Single Unified Auto-Measure Interval Picker */}
              <View style={{ marginTop: 10 }}>
                <PickerRow
                  label="Auto-Measure Interval (synced)"
                  value={formatIntervalWithNext(selectedMetric, currentInterval, nextVitalsAutoAt)}
                  onPress={() =>
                    setPicker({ kind: "interval", metric: selectedMetric, title: titleMap[selectedMetric] })
                  }
                />
              </View>

              {/* Chronological Measurements List (Unified Min / Avg / Max + O2 in a single record) */}
              <View style={{ marginTop: 14 }}>
                <SectionLabel text="CHRONOLOGICAL MEASUREMENTS" />
                {selectedMetric === "vitals" &&
                  [...combinedVitals]
                    .reverse()
                    .slice(0, 24)
                    .map((rec, idx) => {
                      const hrText =
                        rec.hrAvg !== undefined
                          ? `Min ${rec.hrMin ?? rec.hrAvg} · Avg ${rec.hrAvg} · Max ${rec.hrMax ?? rec.hrAvg}`
                          : "HR --";
                      const oxyText = rec.spo2 !== undefined ? `O2 ${rec.spo2}%` : "O2 --";
                      return (
                        <View
                          key={`${rec.timestamp}-${idx}`}
                          style={{
                            paddingHorizontal: 11,
                            paddingVertical: 8,
                            borderRadius: 10,
                            backgroundColor: C_SURFACE,
                            borderWidth: 1,
                            borderColor: C_SURFACE_BORDER,
                            marginTop: 6,
                            gap: 2,
                          }}
                        >
                          <Text style={{ color: C_MUTED, fontSize: 11.5 }} numberOfLines={1}>
                            {formatLogTimestamp(rec.timestamp)}
                            {rec.manual ? " · Manual" : " · Auto"}
                          </Text>
                          <Text style={{ color: C_EMERALD, fontSize: 12, fontWeight: "700" }} numberOfLines={1}>
                            {hrText} · {oxyText}
                          </Text>
                        </View>
                      );
                    })}
                {selectedMetric === "steps" &&
                  [...stepDays].reverse().map((d) => (
                    <View
                      key={d.date}
                      style={{
                        flexDirection: "row",
                        justifyContent: "space-between",
                        paddingHorizontal: 12,
                        paddingVertical: 8,
                        borderRadius: 10,
                        backgroundColor: C_SURFACE,
                        borderWidth: 1,
                        borderColor: C_SURFACE_BORDER,
                        marginTop: 6,
                      }}
                    >
                      <Text style={{ color: C_MUTED, fontSize: 12.5 }}>{d.date}</Text>
                      <Text style={{ color: C_EMERALD, fontSize: 13, fontWeight: "700" }}>
                        {d.steps} steps{d.calories !== undefined ? ` · ${d.calories} kcal` : ""}
                      </Text>
                    </View>
                  ))}
                {selectedMetric === "sleep" &&
                  [...sleepDays].reverse().map((s) => (
                    <View
                      key={s.date}
                      style={{
                        flexDirection: "row",
                        justifyContent: "space-between",
                        paddingHorizontal: 12,
                        paddingVertical: 8,
                        borderRadius: 10,
                        backgroundColor: C_SURFACE,
                        borderWidth: 1,
                        borderColor: C_SURFACE_BORDER,
                        marginTop: 6,
                      }}
                    >
                      <Text style={{ color: C_MUTED, fontSize: 12.5 }}>{s.date}</Text>
                      <Text style={{ color: C_EMERALD, fontSize: 13, fontWeight: "700" }}>
                        {Math.floor(s.totalMinutes / 60)}h {s.totalMinutes % 60}m (D {s.deepMinutes ?? 0}m · L{" "}
                        {s.lightMinutes ?? 0}m · R {s.remMinutes ?? 0}m)
                      </Text>
                    </View>
                  ))}
              </View>
            </ScrollView>
          </View>
        </View>
      );
    };

    // --- Universal Saturn Dark Picker Overlay (replaces giant chip clouds 1-to-1 with Ringly Android dialogs) ---
    const renderPickerOverlay = () => {
      if (!picker) return null;

      let title = "";
      let items: Array<{ id: string; label: string; active: boolean; onSelect: () => void }> = [];

      if (picker.kind === "language") {
        title = "Voice Language";
        items = LANG_OPTIONS.map((o) => ({
          id: o.id,
          label: o.label,
          active: synced.voiceLanguage === o.id,
          onSelect: () => patchSettings({ voiceLanguage: o.id }),
        }));
      } else if (picker.kind === "output") {
        title = "Voice Output Routing";
        items = OUTPUT_OPTIONS.map((o) => ({
          id: o.id,
          label: o.label,
          active: synced.outputPolicy === o.id,
          onSelect: () => patchSettings({ outputPolicy: o.id, paseoSpeakPolicy: o.id }),
        }));
      } else if (picker.kind === "ttsMode") {
        title = "Voice Synthesis Engine";
        items = TTS_OPTIONS.map((o) => ({
          id: o.id,
          label: o.label,
          active: synced.paseoTtsMode === o.id,
          onSelect: () => patchSettings({ paseoTtsMode: o.id }),
        }));
      } else if (picker.kind === "paseoModel") {
        title = `Paseo Agent Model (${allModels.length})`;
        items = filteredModels.map((m) => ({
          id: m.id,
          label: m.label,
          active: synced.paseoModel === m.id,
          onSelect: () => patchSettings({ paseoModel: m.id }),
        }));
      } else if (picker.kind === "paseoAccount") {
        title = "Paseo Account";
        items = [
          {
            id: "auto",
            label: defaultAccountObj ? `Auto (${accountDisplay(defaultAccountObj)})` : "Auto",
            active: !synced.paseoAccountId || synced.paseoAccountId === "auto",
            onSelect: () => patchSettings({ paseoAccountId: "auto" }),
          },
          ...allAccounts.map((acc) => ({
            id: acc.id,
            label: accountDisplay(acc),
            active: synced.paseoAccountId === acc.id,
            onSelect: () => patchSettings({ paseoAccountId: acc.id }),
          })),
        ];
      } else if (picker.kind === "paseoProject") {
        title = "Ringly Session Project";
        items = allProjects.map((proj) => ({
          id: proj.path,
          label: proj.name === proj.path ? proj.path : `${proj.name} · ${proj.path}`,
          active: (synced.paseoProjectPath || "/") === proj.path,
          onSelect: () => patchSettings({ paseoProjectPath: proj.path }),
        }));
      } else if (picker.kind === "paseoAutoArchive") {
        title = "Idle Ringly Chat Timeout";
        items = AUTO_ARCHIVE_OPTIONS.map((mins) => ({
          id: String(mins),
          label: formatAutoArchive(mins),
          active: synced.paseoAutoArchiveMin === mins,
          onSelect: () => patchSettings({ paseoAutoArchiveMin: mins }),
        }));
      } else if (picker.kind === "paseoAutoArchiveAction") {
        title = "When Idle Chat Expires";
        items = IDLE_ACTION_OPTIONS.map((opt) => ({
          id: opt.id,
          label: opt.label,
          active: synced.paseoAutoArchiveAction === opt.id,
          onSelect: () => patchSettings({ paseoAutoArchiveAction: opt.id }),
        }));
      } else if (picker.kind === "paseoThinking") {
        title = "Paseo Thinking Level";
        items = thinkingOptions.map((o) => ({
          id: o.id,
          label: o.label,
          active: synced.paseoThinkingLevel === o.id,
          onSelect: () => patchSettings({ paseoThinkingLevel: o.id }),
        }));
      } else if (picker.kind === "gemModel") {
        title = `Gemini Model (${allGemModels.length})`;
        items = filteredGemModels.map((m) => ({
          id: m.id,
          label:
            m.description && m.description.toLowerCase() !== m.title.toLowerCase()
              ? `${m.title} · ${m.description}`
              : m.title,
          active:
            synced.gemModel.toLowerCase() === m.id.toLowerCase() ||
            synced.gemModel.toLowerCase() === m.title.toLowerCase(),
          onSelect: () => patchSettings({ gemModel: m.id }),
        }));
      } else if (picker.kind === "gemThinking") {
        title = "Gemini Thinking Level";
        items = GEM_THINKING_OPTIONS.map((o) => ({
          id: o.id,
          label: o.label,
          active: normalizedGemThinking === o.id,
          onSelect: () => patchSettings({ gemThinkingLevel: o.id }),
        }));
      } else if (picker.kind === "gemIdleReset") {
        title = "Idle Chat Reset (after Gemini reply)";
        items = AUTO_ARCHIVE_OPTIONS.map((mins) => ({
          id: String(mins),
          label: mins <= 0 ? "Never (keep same chat)" : `${formatAutoArchive(mins)} (delete old)`,
          active: synced.gemIdleResetMin === mins,
          onSelect: () => patchSettings({ gemIdleResetMin: mins }),
        }));
      } else if (picker.kind === "gesture") {
        title = picker.title;
        const slot = picker.slot;
        items = TAP_GESTURE_OPTIONS.map((g) => ({
          id: g.id,
          label: g.label,
          active: synced[slot] === g.id,
          onSelect: () => patchSettings({ [slot]: g.id } as Partial<SyncedSettings>),
        }));
      } else if (picker.kind === "interval") {
        title = `${picker.title} Auto-Measure`;
        const metric = picker.metric;
        const cur =
          metric === "vitals" ? (synced.vitalsIntervalMin ?? synced.hrIntervalMin ?? 60) : synced.stepsSyncIntervalMin;
        items = INTERVAL_OPTIONS.map((mins) => ({
          id: String(mins),
          label: formatInterval(mins),
          active: cur === mins,
          onSelect: () => {
            if (metric === "vitals") {
              patchSettings({ vitalsIntervalMin: mins, hrIntervalMin: mins, spo2IntervalMin: mins });
            } else {
              patchSettings({ stepsSyncIntervalMin: mins });
            }
          },
        }));
      }

      return (
        <View
          style={{
            position: "absolute",
            top: 0,
            right: 0,
            bottom: 0,
            left: 0,
            backgroundColor: "rgba(3, 8, 8, 0.84)",
            justifyContent: "center",
            alignItems: "center",
            padding: 18,
          }}
        >
          <View
            style={{
              width: "100%",
              maxWidth: 520,
              maxHeight: "82%",
              backgroundColor: C_CARD,
              borderColor: C_TEAL_BORDER,
              borderWidth: 1,
              borderRadius: 20,
              padding: 16,
            }}
          >
            <View style={{ flexDirection: "row", alignItems: "center", justifyContent: "space-between", marginBottom: 10 }}>
              <Text style={{ color: C_TEXT, fontSize: 16.5, fontWeight: "700", flex: 1 }} numberOfLines={1}>
                {title}
              </Text>
              <Pressable
                onPress={() => {
                  setModelSearch("");
                  setPicker(null);
                }}
                style={({ pressed }) => ({
                  paddingHorizontal: 12,
                  paddingVertical: 5,
                  borderRadius: 10,
                  backgroundColor: C_SURFACE,
                  borderWidth: 1,
                  borderColor: C_SURFACE_BORDER,
                  opacity: pressed ? 0.78 : 1,
                })}
              >
                <Text style={{ color: C_MUTED, fontSize: 12.5, fontWeight: "600" }}>Close</Text>
              </Pressable>
            </View>

            {(picker.kind === "paseoModel" || picker.kind === "gemModel") && (
              <TextInput
                value={modelSearch}
                onChangeText={setModelSearch}
                placeholder="Search models..."
                placeholderTextColor={C_MUTED}
                autoCorrect={false}
                autoCapitalize="none"
                style={{
                  backgroundColor: C_INPUT,
                  borderColor: C_SURFACE_BORDER,
                  borderWidth: 1,
                  borderRadius: 12,
                  paddingHorizontal: 13,
                  paddingVertical: 9,
                  color: C_TEXT,
                  fontSize: 13.5,
                  marginBottom: 10,
                  flexShrink: 0,
                }}
              />
            )}

            {picker.kind === "paseoModel" && providerNames.length > 2 && (
              <View
                style={{
                  flexDirection: "row",
                  flexWrap: "wrap",
                  gap: 6,
                  marginBottom: 12,
                  flexShrink: 0,
                }}
              >
                {providerNames.map((prov) => {
                  const sel = providerFilter === prov;
                  return (
                    <Pressable
                      key={prov}
                      onPress={() => setProviderFilter(prov)}
                      style={({ pressed }) => ({
                        paddingHorizontal: 11,
                        paddingVertical: 6,
                        borderRadius: 99,
                        backgroundColor: sel ? C_EMERALD_SOFT : C_SURFACE,
                        borderWidth: 1,
                        borderColor: sel ? C_EMERALD : C_SURFACE_BORDER,
                        opacity: pressed ? 0.8 : 1,
                      })}
                    >
                      <Text
                        style={{
                          color: sel ? C_EMERALD : C_MUTED,
                          fontSize: 12,
                          fontWeight: "700",
                          lineHeight: 16,
                        }}
                      >
                        {prov === "all" ? "All" : prov}
                      </Text>
                    </Pressable>
                  );
                })}
              </View>
            )}

            <ScrollView showsVerticalScrollIndicator={false}>
              <View style={{ gap: 6 }}>
                {items.map((item) => (
                  <Pressable
                    key={item.id}
                    onPress={() => {
                      item.onSelect();
                      setModelSearch("");
                      setPicker(null);
                    }}
                    style={({ pressed }) => ({
                      flexDirection: "row",
                      alignItems: "center",
                      justifyContent: "space-between",
                      paddingHorizontal: 13,
                      paddingVertical: 11,
                      borderRadius: 12,
                      backgroundColor: item.active ? C_TAB_ACTIVE : C_SURFACE,
                      borderWidth: 1,
                      borderColor: item.active ? C_EMERALD : C_SURFACE_BORDER,
                      opacity: pressed ? 0.8 : 1,
                    })}
                  >
                    <Text
                      style={{
                        color: item.active ? C_EMERALD : C_TEXT,
                        fontSize: 13.5,
                        fontWeight: item.active ? "700" : "500",
                        flex: 1,
                      }}
                      numberOfLines={1}
                    >
                      {item.label}
                    </Text>
                    {item.active && (
                      <Text style={{ color: C_EMERALD, fontSize: 13, fontWeight: "700", marginLeft: 8 }}>✓</Text>
                    )}
                  </Pressable>
                ))}
              </View>
            </ScrollView>
          </View>
        </View>
      );
    };

    const ringPillText = isRingConnected
      ? device?.battery !== undefined
        ? `Ring ${device.battery}%`
        : "Ring ON"
      : "Ring OFF";

    return (
      <View
        style={{
          flex: 1,
          width: "100%",
          backgroundColor: C_BG,
        }}
      >
        {/* Full-bleed Ringly Saturn Shell */}
        <View
          style={{
            flex: 1,
            width: "100%",
            backgroundColor: C_BG,
          }}
        >
          {/* Top Cosmic Header */}
          <View
            style={{
              flexDirection: "row",
              alignItems: "center",
              paddingHorizontal: layout.compact ? 18 : 24,
              paddingTop: 14,
              paddingBottom: 10,
              gap: 6,
            }}
          >
            <Text style={{ color: C_TEXT, fontSize: 22, fontWeight: "700", flex: 1 }}>Ringly</Text>
            <StatusPill text={ringPillText} active={isRingConnected} />
            <StatusPill text="Paseo" active={isPaseoConnected} />
            <StatusPill text="Buds" active={isBudsConnected} />
            <StatusPill text="Logs" active={isLogsGranted} />
          </View>

          {toastText && (
            <View
              style={{
                marginHorizontal: 16,
                marginBottom: 6,
                paddingHorizontal: 12,
                paddingVertical: 7,
                borderRadius: 10,
                backgroundColor: C_CYAN_SOFT,
                borderWidth: 1,
                borderColor: C_CYAN_STROKE,
              }}
            >
              <Text style={{ color: C_CYAN, fontSize: 12, fontWeight: "600", textAlign: "center" }}>
                {toastText}
              </Text>
            </View>
          )}

          {/* Main Scrollable Tab Content */}
          <ScrollView
            style={{ flex: 1 }}
            contentContainerStyle={{
              paddingHorizontal: layout.compact ? 16 : 24,
              paddingTop: 2,
              paddingBottom: 22,
            }}
            showsVerticalScrollIndicator={false}
          >
            {/* ==================== TAB 0 (LEFT): PLATFORMS ==================== */}
            {activeTab === "platforms" && (
              <View>
                {/* LANGUAGE & INPUT & OUTPUT Card (with Mic Priority moved inside!) */}
                <View style={[cardStyle, { marginTop: 4 }]}>
                  <SectionLabel text="LANGUAGE & INPUT & OUTPUT" />
                  <PickerRow
                    label="Spoken Language (IT / EN · synced)"
                    value={langLabel}
                    onPress={() => setPicker({ kind: "language" })}
                  />

                  <Text
                    style={{
                      color: C_MUTED,
                      fontSize: 10.5,
                      fontWeight: "700",
                      letterSpacing: 0.8,
                      marginTop: 13,
                      marginBottom: 6,
                    }}
                  >
                    MICROPHONE PRIORITY (AUTO-FALLBACK)
                  </Text>
                  <View style={{ gap: 8 }}>
                    {micOrder.map((src, idx) => {
                      const meta = MIC_META[src];
                      const suffix =
                        src === "earbuds" ? (isBudsHasMic ? " · Mic Ready" : " · No Mic Detected") : "";
                      return (
                        <View
                          key={src}
                          style={{
                            flexDirection: "row",
                            alignItems: "center",
                            paddingHorizontal: 12,
                            paddingVertical: 10,
                            borderRadius: 12,
                            backgroundColor: C_SURFACE,
                            borderWidth: 1,
                            borderColor: C_SURFACE_BORDER,
                            gap: 8,
                          }}
                        >
                          <View
                            style={{
                              paddingHorizontal: 7,
                              paddingVertical: 3,
                              borderRadius: 7,
                              backgroundColor: C_EMERALD_SOFT,
                              borderWidth: 1,
                              borderColor: C_EMERALD_STROKE,
                            }}
                          >
                            <Text style={{ color: C_EMERALD, fontSize: 11.5, fontWeight: "700" }}>
                              #{idx + 1}
                            </Text>
                          </View>
                          <View style={{ flex: 1 }}>
                            <Text style={{ color: C_TEXT, fontSize: 13.5, fontWeight: "700" }} numberOfLines={1}>
                              {meta.label}
                              {suffix}
                            </Text>
                            <Text style={{ color: C_MUTED, fontSize: 11 }} numberOfLines={1}>
                              {meta.detail}
                            </Text>
                          </View>
                          <View style={{ flexDirection: "row", gap: 4 }}>
                            <SmallMoveButton
                              symbol="↑"
                              enabled={idx > 0}
                              onPress={() => patchSettings({ micInputOrder: moveItem(micOrder, idx, -1) })}
                            />
                            <SmallMoveButton
                              symbol="↓"
                              enabled={idx < micOrder.length - 1}
                              onPress={() => patchSettings({ micInputOrder: moveItem(micOrder, idx, 1) })}
                            />
                          </View>
                        </View>
                      );
                    })}
                  </View>

                  <View style={{ marginTop: 10 }}>
                    <PickerRow
                      label="Voice Output Routing"
                      value={outputLabel}
                      onPress={() => setPicker({ kind: "output" })}
                    />
                  </View>
                </View>

                <Text
                  style={{
                    color: C_CYAN,
                    fontSize: 11,
                    fontWeight: "700",
                    letterSpacing: 0.9,
                    marginTop: 14,
                    marginLeft: 4,
                  }}
                >
                  PLATFORM PRIORITY ORDER (FALLBACK TOP → BOTTOM)
                </Text>

                {platformOrder.map((plat, idx) => {
                  const meta = PLATFORM_META[plat];
                  const isPaseoCard = plat === "paseo";
                  const enabled = isPaseoCard ? synced.paseoEnabled : synced.geminiAssistantEnabled;
                  return (
                    <View key={plat} style={cardStyle}>
                      <View style={{ flexDirection: "row", alignItems: "center", gap: 8 }}>
                        <View
                          style={{
                            paddingHorizontal: 8,
                            paddingVertical: 4,
                            borderRadius: 8,
                            backgroundColor: C_CYAN_SOFT,
                            borderWidth: 1,
                            borderColor: C_CYAN_STROKE,
                          }}
                        >
                          <Text style={{ color: C_CYAN, fontSize: 12, fontWeight: "700" }}>#{idx + 1}</Text>
                        </View>
                        <View style={{ flex: 1 }}>
                          <Text style={{ color: C_TEXT, fontSize: 15.5, fontWeight: "700" }} numberOfLines={1}>
                            {meta.label}
                          </Text>
                          <Text style={{ color: C_MUTED, fontSize: 11.5 }} numberOfLines={2}>
                            {meta.subtitle}
                          </Text>
                        </View>
                        <SmallMoveButton
                          symbol="↑"
                          enabled={idx > 0}
                          onPress={() => patchSettings({ platformPriority: moveItem(platformOrder, idx, -1) })}
                        />
                        <SmallMoveButton
                          symbol="↓"
                          enabled={idx < platformOrder.length - 1}
                          onPress={() => patchSettings({ platformPriority: moveItem(platformOrder, idx, 1) })}
                        />
                        <Switch
                          value={enabled}
                          trackColor={{ false: C_SURFACE_BORDER, true: C_TEAL_DARK }}
                          thumbColor={enabled ? C_EMERALD : C_GREY_OFF}
                          onValueChange={(v) => {
                            if (isPaseoCard) patchSettings({ paseoEnabled: v });
                            else patchSettings({ geminiAssistantEnabled: v });
                          }}
                        />
                      </View>

                      {plat === "paseo" && (
                        <View style={{ marginTop: 10, gap: 8 }}>
                          <Text style={{ color: isPaseoConnected ? C_EMERALD : C_GREY_OFF, fontSize: 12.5 }}>
                            {isPaseoConnected
                              ? "Connected · Paseo daemon online (2-way synced)"
                              : "Disconnected from Paseo daemon"}
                          </Text>

                          <View style={{ flexDirection: "row", gap: 8 }}>
                            <View
                              style={{
                                flex: 1.1,
                                paddingVertical: 11,
                                borderRadius: 13,
                                alignItems: "center",
                                backgroundColor: isPaseoConnected ? C_EMERALD_SOFT : C_EMERALD,
                                borderWidth: isPaseoConnected ? 1 : 0,
                                borderColor: C_EMERALD,
                              }}
                            >
                              <Text
                                style={{
                                  color: isPaseoConnected ? C_EMERALD : C_DARK_INK,
                                  fontSize: 13.5,
                                  fontWeight: "700",
                                }}
                              >
                                {isPaseoConnected ? "Connected" : "Connect"}
                              </Text>
                            </View>
                            <Pressable
                              onPress={() => {
                                void providersQuery.refetch();
                                showToast("Refreshed Paseo models");
                              }}
                              style={({ pressed }) => ({
                                flex: 1,
                                paddingVertical: 11,
                                borderRadius: 13,
                                alignItems: "center",
                                backgroundColor: C_SURFACE,
                                borderWidth: 1,
                                borderColor: C_SURFACE_BORDER,
                                opacity: pressed ? 0.8 : 1,
                              })}
                            >
                              <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600" }}>
                                Refresh Models
                              </Text>
                            </Pressable>
                          </View>

                          <PickerRow
                            label="Paseo Agent Model"
                            value={paseoModelLabel}
                            onPress={() => {
                              setModelSearch("");
                              setPicker({ kind: "paseoModel" });
                            }}
                          />
                          {supportsAccountSelection && (
                            <PickerRow
                              label="Paseo Account"
                              value={paseoAccountLabel}
                              onPress={() => setPicker({ kind: "paseoAccount" })}
                            />
                          )}
                          <PickerRow
                            label="Paseo Thinking Level"
                            value={paseoThinkingLabel}
                            onPress={() => setPicker({ kind: "paseoThinking" })}
                          />
                          <PickerRow
                            label="Voice Synthesis Engine"
                            value={ttsLabel}
                            onPress={() => setPicker({ kind: "ttsMode" })}
                          />
                          <PickerRow
                            label="Ringly Session Project"
                            value={paseoProjectLabel}
                            onPress={() => setPicker({ kind: "paseoProject" })}
                          />
                          <PickerRow
                            label="Idle Ringly Chat Timeout"
                            value={paseoAutoArchiveLabel}
                            onPress={() => setPicker({ kind: "paseoAutoArchive" })}
                          />
                          {synced.paseoAutoArchiveMin > 0 && (
                            <PickerRow
                              label="When Idle Chat Expires"
                              value={paseoIdleActionLabel}
                              onPress={() => setPicker({ kind: "paseoAutoArchiveAction" })}
                            />
                          )}
                        </View>
                      )}

                      {plat === "gemini_assistant" && (
                        <View style={{ marginTop: 10, gap: 8 }}>
                          <Text style={{ color: hasGemAccounts ? C_EMERALD : C_GREY_OFF, fontSize: 12.5 }}>
                            {hasGemAccounts
                              ? `Standalone on phone · ${gemAccountCount} account(s) signed in`
                              : "Sign in directly on your phone inside Ringly APK"}
                          </Text>

                          {/* Account selection is strictly read-only in Paseo (signed in on phone only) */}
                          <View
                            style={{
                              flexDirection: "row",
                              alignItems: "center",
                              justifyContent: "space-between",
                              paddingHorizontal: 13,
                              paddingVertical: 11,
                              borderRadius: 12,
                              backgroundColor: C_SURFACE,
                              borderWidth: 1,
                              borderColor: C_SURFACE_BORDER,
                            }}
                          >
                            <View style={{ flex: 1 }}>
                              <Text style={{ color: C_MUTED, fontSize: 11.5 }}>Gemini Account (Phone Only)</Text>
                              <Text style={{ color: C_TEXT, fontSize: 13.5, fontWeight: "600", marginTop: 2 }} numberOfLines={1}>
                                {gemAccountLabel}
                              </Text>
                            </View>
                            <View
                              style={{
                                paddingHorizontal: 8,
                                paddingVertical: 3,
                                borderRadius: 8,
                                backgroundColor: C_GREY_SOFT,
                                borderWidth: 1,
                                borderColor: C_GREY_STROKE,
                              }}
                            >
                              <Text style={{ color: C_MUTED, fontSize: 10.5, fontWeight: "600" }}>Read-only</Text>
                            </View>
                          </View>

                          <PickerRow
                            label="Gemini Model"
                            value={gemModelLabel}
                            onPress={() => {
                              setModelSearch("");
                              setPicker({ kind: "gemModel" });
                            }}
                          />
                          <PickerRow
                            label="Gemini Thinking Level"
                            value={gemThinkingLabel}
                            onPress={() => setPicker({ kind: "gemThinking" })}
                          />
                          <PickerRow
                            label="Idle Chat Reset"
                            value={gemIdleResetLabel}
                            onPress={() => setPicker({ kind: "gemIdleReset" })}
                          />

                          <View style={{ flexDirection: "row", gap: 8 }}>
                            <View
                              style={{
                                flex: 1,
                                paddingHorizontal: 12,
                                paddingVertical: 9,
                                borderRadius: 12,
                                backgroundColor: C_SURFACE,
                                borderWidth: 1,
                                borderColor: C_SURFACE_BORDER,
                              }}
                            >
                              <Text style={{ color: C_MUTED, fontSize: 11 }}>Skills (Phone)</Text>
                              <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600", marginTop: 2 }}>
                                {gemSkillsCount} active
                              </Text>
                            </View>
                            <View
                              style={{
                                flex: 1,
                                paddingHorizontal: 12,
                                paddingVertical: 9,
                                borderRadius: 12,
                                backgroundColor: C_SURFACE,
                                borderWidth: 1,
                                borderColor: C_SURFACE_BORDER,
                              }}
                            >
                              <Text style={{ color: C_MUTED, fontSize: 11 }}>MCP Servers (Phone)</Text>
                              <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600", marginTop: 2 }}>
                                {gemMcpCount} active
                              </Text>
                            </View>
                          </View>

                          <View style={{ flexDirection: "row", gap: 8 }}>
                            <Pressable
                              onPress={() => commandMutation.mutate("test_gemini_assistant")}
                              style={({ pressed }) => ({
                                flex: 1,
                                paddingVertical: 11,
                                borderRadius: 13,
                                alignItems: "center",
                                backgroundColor: C_SURFACE,
                                borderWidth: 1,
                                borderColor: C_SURFACE_BORDER,
                                opacity: pressed ? 0.82 : 1,
                              })}
                            >
                              <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600" }} numberOfLines={1}>
                                Test Session
                              </Text>
                            </Pressable>
                            <Pressable
                              onPress={() => commandMutation.mutate("new_gem_chat")}
                              style={({ pressed }) => ({
                                flex: 1,
                                paddingVertical: 11,
                                borderRadius: 13,
                                alignItems: "center",
                                backgroundColor: C_SURFACE,
                                borderWidth: 1,
                                borderColor: C_SURFACE_BORDER,
                                opacity: pressed ? 0.82 : 1,
                              })}
                            >
                              <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600" }} numberOfLines={1}>
                                New Chat
                              </Text>
                            </Pressable>
                          </View>

                          <Text style={{ color: C_MUTED, fontSize: 11.5 }}>
                            Runs standalone on your phone (automatic fallback when Paseo daemon is off). Account sign-in
                            stays strictly on-device.
                          </Text>
                        </View>
                      )}
                    </View>
                  );
                })}
              </View>
            )}

            {/* ==================== TAB 1 (MIDDLE — DEFAULT): ORBIT ==================== */}
            {activeTab === "orbit" && (
              <View>
                {/* Saturn Hero Card */}
                <View style={[cardStyle, { marginTop: 4, alignItems: "center" }]}>
                  <SaturnOrbHero connected={isRingConnected} battery={device?.battery} />
                  <Text style={{ color: C_TEXT, fontSize: 18, fontWeight: "700", textAlign: "center" }}>
                    {device?.name ?? "SR116 Smart Ring"}
                  </Text>
                  <Text
                    style={{
                      color: C_MUTED,
                      fontSize: 12.5,
                      textAlign: "center",
                      marginTop: 3,
                      marginBottom: 12,
                    }}
                  >
                    {isFinding
                      ? "Ring LED beeping — tap Stop when found"
                      : isRingConnected
                        ? `Connected${device?.firmware ? ` · ${device.firmware}` : ""}`
                        : "Waiting for Ringly Android phone sync…"}
                  </Text>

                  <Pressable
                    onPress={() => commandMutation.mutate(isFinding ? "stop_find_ring" : "find_ring")}
                    style={({ pressed }) => ({
                      width: "100%",
                      paddingVertical: 12,
                      borderRadius: 13,
                      alignItems: "center",
                      backgroundColor: isFinding ? C_DANGER_SOFT : C_SURFACE,
                      borderWidth: 1,
                      borderColor: isFinding ? C_DANGER : C_SURFACE_BORDER,
                      opacity: pressed ? 0.82 : 1,
                    })}
                  >
                    <Text
                      style={{
                        color: isFinding ? C_DANGER : C_TEXT,
                        fontSize: 13.5,
                        fontWeight: isFinding ? "700" : "600",
                      }}
                    >
                      {isFinding ? "Stop" : "Find Ring"}
                    </Text>
                  </Pressable>
                </View>

                {/* Unified Featured Vitals Tile (Heart Rate + Oxygen fused) above symmetrical Steps | Sleep row */}
                <Pressable
                  onPress={() => setSelectedMetric("vitals")}
                  style={({ pressed }) => ({
                    marginTop: 12,
                    backgroundColor: C_CARD,
                    borderColor: C_CARD_BORDER,
                    borderWidth: 1,
                    borderRadius: 16,
                    padding: 14,
                    opacity: pressed ? 0.82 : 1,
                  })}
                >
                  <View style={{ flexDirection: "row", alignItems: "center" }}>
                    <Text
                      style={{
                        color: C_CYAN,
                        fontSize: 11,
                        fontWeight: "700",
                        letterSpacing: 0.8,
                        flex: 1,
                      }}
                      numberOfLines={1}
                    >
                      VITALS · HEART RATE & OXYGEN
                    </Text>
                    <Text style={{ color: C_CYAN, fontSize: 16 }}>›</Text>
                  </View>
                  <Text
                    style={{
                      color: measuringVitals ? C_CYAN : C_TEXT,
                      fontSize: measuringVitals ? 19 : 22,
                      fontWeight: "700",
                      marginTop: 4,
                    }}
                    numberOfLines={1}
                  >
                    {measuringVitals
                      ? "Measuring..."
                      : `${health?.latestHeartRate ? `${Math.round(health.latestHeartRate.bpm)} bpm` : "-- bpm"}  ·  ${health?.latestSpo2 ? `${Math.round(health.latestSpo2.percent)}% O2` : "--% O2"}`}
                  </Text>
                  <Text style={{ color: C_MUTED, fontSize: 11.5, marginTop: 2 }} numberOfLines={1}>
                    {measuringVitals
                      ? vitalsStatusText || "Optical sensor active…"
                      : health?.latestVitals && dayHrSummary
                        ? `${formatLogTimestamp(health.latestVitals.timestamp)} · Min ${dayHrSummary.min} · Avg ${dayHrSummary.avg} · Max ${dayHrSummary.max}`
                        : health?.latestVitals
                          ? `${formatLogTimestamp(health.latestVitals.timestamp)} · Min ${health.latestVitals.hrMin ?? "--"} · Avg ${health.latestVitals.hrAvg ?? "--"} · Max ${health.latestVitals.hrMax ?? "--"}`
                          : `Auto: ${formatIntervalWithNext("vitals", synced.vitalsIntervalMin ?? synced.hrIntervalMin ?? 60, nextVitalsAutoAt)}`}
                  </Text>
                </Pressable>

                <View style={{ flexDirection: "row", gap: 12, marginTop: 12 }}>
                  {[
                    {
                      id: "steps" as const,
                      label: "STEPS TODAY",
                      accent: C_EMERALD,
                      measuring: syncingSteps,
                      value: syncingSteps
                        ? "Measuring..."
                        : health?.todaySteps
                          ? `${health.todaySteps.steps}`
                          : "--",
                      sub: syncingSteps
                        ? "Syncing from SR116…"
                        : health?.todaySteps
                          ? `${health.todaySteps.calories ?? 0} kcal · ${health.todaySteps.distanceMeters ?? 0} m`
                          : "Tap for chart",
                    },
                    {
                      id: "sleep" as const,
                      label: "SLEEP TRACKER",
                      accent: C_ICE_BLUE,
                      measuring: syncingSleep,
                      value: syncingSleep
                        ? "Measuring..."
                        : health?.latestSleep
                          ? `${Math.floor(health.latestSleep.totalMinutes / 60)}h ${health.latestSleep.totalMinutes % 60}m`
                          : "--",
                      sub: syncingSleep
                        ? "Syncing sleep…"
                        : health?.latestSleep
                          ? `D ${health.latestSleep.deepMinutes ?? 0}m · L ${health.latestSleep.lightMinutes ?? 0}m · R ${health.latestSleep.remMinutes ?? 0}m`
                          : "Tap for chart",
                    },
                  ].map((tile) => (
                    <Pressable
                      key={tile.id}
                      onPress={() => setSelectedMetric(tile.id)}
                      style={({ pressed }) => ({
                        flex: 1,
                        backgroundColor: C_CARD,
                        borderColor: C_CARD_BORDER,
                        borderWidth: 1,
                        borderRadius: 16,
                        padding: 14,
                        opacity: pressed ? 0.82 : 1,
                      })}
                    >
                      <View style={{ flexDirection: "row", alignItems: "center" }}>
                        <Text
                          style={{
                            color: tile.accent,
                            fontSize: 11,
                            fontWeight: "700",
                            letterSpacing: 0.8,
                            flex: 1,
                          }}
                          numberOfLines={1}
                        >
                          {tile.label}
                        </Text>
                        <Text style={{ color: tile.accent, fontSize: 16 }}>›</Text>
                      </View>
                      <Text
                        style={{
                          color: tile.measuring ? C_CYAN : C_TEXT,
                          fontSize: tile.measuring ? 19 : 24,
                          fontWeight: "700",
                          marginTop: 4,
                        }}
                        numberOfLines={1}
                      >
                        {tile.value}
                      </Text>
                      <Text style={{ color: C_MUTED, fontSize: 11.5, marginTop: 2 }} numberOfLines={1}>
                        {tile.sub}
                      </Text>
                    </Pressable>
                  ))}
                </View>

                {/* Android Health Connect Card */}
                <View style={cardStyle}>
                  <SectionLabel text="ANDROID HEALTH CONNECT" />
                  <View style={{ flexDirection: "row", alignItems: "center", paddingVertical: 6 }}>
                    <Text style={{ color: C_TEXT, fontSize: 13, flex: 1, marginRight: 10 }}>
                      Auto-export health data daily
                    </Text>
                    <Switch
                      value={synced.autoHealthExportDaily}
                      trackColor={{ false: C_SURFACE_BORDER, true: C_TEAL_DARK }}
                      thumbColor={synced.autoHealthExportDaily ? C_EMERALD : C_GREY_OFF}
                      onValueChange={(v) => patchSettings({ autoHealthExportDaily: v })}
                    />
                  </View>
                  <Text style={{ color: C_MUTED, fontSize: 12, marginTop: 2, marginBottom: 10 }}>
                    Syncs automatically to Ringly & daily to Health Connect
                  </Text>
                  <Pressable
                    onPress={() => commandMutation.mutate("export_health_connect")}
                    style={({ pressed }) => ({
                      paddingVertical: 12,
                      borderRadius: 13,
                      alignItems: "center",
                      backgroundColor: C_BTN_TEAL,
                      borderWidth: 1,
                      borderColor: C_TEAL_BRIGHT,
                      opacity: pressed ? 0.82 : 1,
                    })}
                  >
                    <Text style={{ color: C_DARK_INK, fontSize: 13.5, fontWeight: "700" }}>
                      Export to Health Connect Now
                    </Text>
                  </Pressable>
                </View>
              </View>
            )}

            {/* ==================== TAB 2 (RIGHT): SETTINGS ==================== */}
            {activeTab === "settings" && (
              <View>
                {/* SR116 Ring Hardware Card */}
                <View style={[cardStyle, { marginTop: 4 }]}>
                  <SectionLabel text="SR116 RING HARDWARE" />
                  <Text style={{ color: C_TEXT, fontSize: 13.5, lineHeight: 20 }}>
                    {device?.name ?? "SR116-07A9"}
                    {device?.address ? ` (${device.address})` : ""}
                    {"\n"}Status: {isRingConnected ? "Connected" : "Disconnected"}
                    {device?.firmware ? ` · ${device.firmware}` : ""}
                  </Text>
                  <Text
                    style={{
                      color: isRingConnected ? C_EMERALD : C_GREY_OFF,
                      fontSize: 12,
                      marginTop: 4,
                      marginBottom: 10,
                    }}
                  >
                    Ringly Android app is authoritative on connect · live 2-way sync active
                  </Text>

                  <View style={{ flexDirection: "row", gap: 8 }}>
                    <Pressable
                      onPress={() => {
                        if (isRingConnected) showToast("SR116 is already connected");
                        else commandMutation.mutate("reconnect_ring");
                      }}
                      style={({ pressed }) => ({
                        flex: 1,
                        paddingVertical: 11,
                        borderRadius: 13,
                        alignItems: "center",
                        backgroundColor: isRingConnected ? C_EMERALD_SOFT : C_EMERALD,
                        borderWidth: isRingConnected ? 1 : 0,
                        borderColor: C_EMERALD,
                        opacity: pressed ? 0.82 : 1,
                      })}
                    >
                      <Text
                        style={{
                          color: isRingConnected ? C_EMERALD : C_DARK_INK,
                          fontSize: 13.5,
                          fontWeight: "700",
                        }}
                        numberOfLines={1}
                      >
                        {isRingConnected ? "Connected" : "Connect"}
                      </Text>
                    </Pressable>

                    <Pressable
                      onPress={() => commandMutation.mutate("disconnect_ring")}
                      style={({ pressed }) => ({
                        flex: 1,
                        paddingVertical: 11,
                        borderRadius: 13,
                        alignItems: "center",
                        backgroundColor: C_SURFACE,
                        borderWidth: 1,
                        borderColor: C_SURFACE_BORDER,
                        opacity: pressed ? 0.82 : 1,
                      })}
                    >
                      <Text style={{ color: C_TEXT, fontSize: 13, fontWeight: "600" }} numberOfLines={1}>
                        Disconnect
                      </Text>
                    </Pressable>
                  </View>

                  <View style={{ flexDirection: "row", gap: 8, marginTop: 8 }}>
                    <Pressable
                      onPress={() =>
                        showToast(
                          isCompanionBound
                            ? "Ring bound via Android CompanionDeviceManager"
                            : "Open Ringly on phone → Settings → Bind Ring to register OS companion wake",
                        )
                      }
                      style={({ pressed }) => ({
                        flex: 1,
                        paddingVertical: 11,
                        paddingHorizontal: 6,
                        borderRadius: 13,
                        alignItems: "center",
                        backgroundColor: isCompanionBound ? C_EMERALD_SOFT : C_EMERALD,
                        borderWidth: isCompanionBound ? 1 : 0,
                        borderColor: C_EMERALD,
                        opacity: pressed ? 0.82 : 1,
                      })}
                    >
                      <Text
                        style={{
                          color: isCompanionBound ? C_EMERALD : C_DARK_INK,
                          fontSize: 12.5,
                          fontWeight: "700",
                        }}
                        numberOfLines={1}
                      >
                        Bind Ring
                      </Text>
                    </Pressable>

                    <Pressable
                      onPress={() =>
                        showToast(
                          isAutostartConfigured
                            ? "Background Autostart configured on phone"
                            : "Open Ringly on phone → Settings → Autostart to allow background wake",
                        )
                      }
                      style={({ pressed }) => ({
                        flex: 1,
                        paddingVertical: 11,
                        paddingHorizontal: 6,
                        borderRadius: 13,
                        alignItems: "center",
                        backgroundColor: isAutostartConfigured ? C_EMERALD_SOFT : C_EMERALD,
                        borderWidth: isAutostartConfigured ? 1 : 0,
                        borderColor: C_EMERALD,
                        opacity: pressed ? 0.82 : 1,
                      })}
                    >
                      <Text
                        style={{
                          color: isAutostartConfigured ? C_EMERALD : C_DARK_INK,
                          fontSize: 12.5,
                          fontWeight: "700",
                        }}
                        numberOfLines={1}
                      >
                        Autostart
                      </Text>
                    </Pressable>

                    <Pressable
                      onPress={() =>
                        showToast(
                          isBatteryUnrestricted
                            ? "Battery optimization: Unrestricted on phone"
                            : "Open Ringly on phone → Settings → Battery to allow unrestricted background",
                        )
                      }
                      style={({ pressed }) => ({
                        flex: 1,
                        paddingVertical: 11,
                        paddingHorizontal: 6,
                        borderRadius: 13,
                        alignItems: "center",
                        backgroundColor: isBatteryUnrestricted ? C_EMERALD_SOFT : C_EMERALD,
                        borderWidth: isBatteryUnrestricted ? 1 : 0,
                        borderColor: C_EMERALD,
                        opacity: pressed ? 0.82 : 1,
                      })}
                    >
                      <Text
                        style={{
                          color: isBatteryUnrestricted ? C_EMERALD : C_DARK_INK,
                          fontSize: 12.5,
                          fontWeight: "700",
                        }}
                        numberOfLines={1}
                      >
                        Battery
                      </Text>
                    </Pressable>
                  </View>
                </View>

                {/* Ring Button & Tap Remapper Card */}
                <View style={cardStyle}>
                  <SectionLabel text="RING BUTTON & TAP REMAPPER (SYNCED)" />
                  <View style={{ flexDirection: "row", alignItems: "center", marginTop: 2, marginBottom: 8, paddingVertical: 4 }}>
                    <View style={{ flex: 1, marginRight: 10 }}>
                      <Text style={{ color: C_TEXT, fontSize: 13.5 }}>Hold Button Voice Assistant</Text>
                      <Text style={{ color: C_MUTED, fontSize: 11, marginTop: 2 }}>
                        Always uses Platforms priority order
                      </Text>
                    </View>
                    <Switch
                      value={synced.holdVoiceEnabled}
                      trackColor={{ false: C_SURFACE_BORDER, true: C_TEAL_DARK }}
                      thumbColor={synced.holdVoiceEnabled ? C_EMERALD : C_GREY_OFF}
                      onValueChange={(v) => patchSettings({ holdVoiceEnabled: v })}
                    />
                  </View>
                  <View style={{ gap: 8 }}>
                    {(
                      [
                        { slot: "holdStartAction", title: "Hold Start" },
                        { slot: "holdEndAction", title: "Hold End" },
                        { slot: "tap1Action", title: "1x Single Tap" },
                        { slot: "tap2Action", title: "2x Double Tap" },
                        { slot: "tap3Action", title: "3x Triple Tap" },
                        { slot: "tap4Action", title: "4x Quadruple Tap" },
                      ] as Array<{ slot: GestureSlotId; title: string }>
                    ).map((row) => (
                      <PickerRow
                        key={row.slot}
                        label={row.title}
                        value={gestureLabel(synced[row.slot])}
                        onPress={() => setPicker({ kind: "gesture", slot: row.slot, title: row.title })}
                      />
                    ))}
                  </View>

                  <View style={{ flexDirection: "row", alignItems: "center", marginTop: 12, paddingVertical: 4 }}>
                    <View style={{ flex: 1, marginRight: 10 }}>
                      <Text style={{ color: C_TEXT, fontSize: 13 }}>
                        Taps (1x–3x) only when screen is locked
                      </Text>
                      <Text style={{ color: C_MUTED, fontSize: 11, marginTop: 2 }}>
                        Turns ring HID off while unlocked — 4x tap & Hold always work
                      </Text>
                    </View>
                    <Switch
                      value={synced.tapsOnlyWhenLocked}
                      trackColor={{ false: C_SURFACE_BORDER, true: C_TEAL_DARK }}
                      thumbColor={synced.tapsOnlyWhenLocked ? C_EMERALD : C_GREY_OFF}
                      onValueChange={(v) => patchSettings({ tapsOnlyWhenLocked: v })}
                    />
                  </View>

                  <View style={{ flexDirection: "row", alignItems: "center", marginTop: 6, paddingVertical: 4 }}>
                    <Text style={{ color: C_TEXT, fontSize: 13, flex: 1, marginRight: 10 }}>
                      Broadcast Tasker intents (com.ringly.TAP_1..4)
                    </Text>
                    <Switch
                      value={synced.taskerBroadcastsEnabled}
                      trackColor={{ false: C_SURFACE_BORDER, true: C_TEAL_DARK }}
                      thumbColor={synced.taskerBroadcastsEnabled ? C_EMERALD : C_GREY_OFF}
                      onValueChange={(v) => patchSettings({ taskerBroadcastsEnabled: v })}
                    />
                  </View>

                  <View
                    style={{
                      marginTop: 8,
                      paddingHorizontal: 12,
                      paddingVertical: 10,
                      borderRadius: 12,
                      backgroundColor: C_INPUT,
                      borderWidth: 1,
                      borderColor: C_CARD_BORDER,
                    }}
                  >
                    <Text
                      style={{
                        color: C_CYAN,
                        fontSize: 10.5,
                        fontWeight: "700",
                        letterSpacing: 0.8,
                      }}
                    >
                      TASKER QUICK SETUP
                    </Text>
                    <Text style={{ color: C_MUTED, fontSize: 11.5, lineHeight: 17, marginTop: 4 }}>
                      {"1. Open Tasker → Profiles → + → Event → System → Intent Received\n" +
                        "2. Set Action to com.ringly.TAP_1 (or TAP_2, TAP_3, TAP_4, HOLD_START, HOLD_END)\n" +
                        "3. Go back and link any Task (optional vars: %tap_count, %battery, %steps, %hr)"}
                    </Text>
                  </View>
                </View>
              </View>
            )}
          </ScrollView>

          {/* Fixed Bottom 3-Tab Dock: Platforms (left) | Orbit (middle) | Settings (right) */}
          <View
            style={{
              flexDirection: "row",
              backgroundColor: C_NAV_BG,
              borderTopWidth: 1,
              borderTopColor: C_CARD_BORDER,
              paddingHorizontal: 12,
              paddingTop: 8,
              paddingBottom: 12,
              gap: 8,
            }}
          >
            {(
              [
                { id: "platforms", label: "Platforms" },
                { id: "orbit", label: "Orbit" },
                { id: "settings", label: "Settings" },
              ] as Array<{ id: TabId; label: string }>
            ).map((tab) => {
              const selected = activeTab === tab.id;
              return (
                <Pressable
                  key={tab.id}
                  onPress={() => setActiveTab(tab.id)}
                  style={({ pressed }) => ({
                    flex: 1,
                    alignItems: "center",
                    justifyContent: "center",
                    paddingVertical: 11,
                    borderRadius: 12,
                    backgroundColor: selected ? C_TAB_ACTIVE : "transparent",
                    borderWidth: 1,
                    borderColor: selected ? C_TEAL_BORDER : "transparent",
                    opacity: pressed ? 0.8 : 1,
                  })}
                >
                  <Text
                    style={{
                      color: selected ? C_EMERALD : C_MUTED,
                      fontSize: 13.5,
                      fontWeight: selected ? "700" : "500",
                    }}
                    numberOfLines={1}
                  >
                    {tab.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>

          {renderHealthDetailOverlay()}
          {renderPickerOverlay()}
        </View>
      </View>
    );
  };
}
