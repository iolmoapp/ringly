import {
  type PluginHostProps,
  useRpc,
  useSettings,
} from "@getpaseo/plugin/client";
import { useQuery } from "@tanstack/react-query";
import { useEffect, useMemo, useState } from "react";
import { Pressable, ScrollView, Text, TextInput, View } from "react-native";
import {
  DEFAULT_RINGLY_CONFIG,
  ringlySettings,
  ringlyStatusRpc,
} from "../shared/contracts";

const SATURN_EMERALD = "#22D37A";
const SATURN_SOFT_TEAL = "rgba(20, 184, 166, 0.16)";
const SATURN_DARK_INK = "#041612";

export function RinglySettingsScreen({ theme, layout }: PluginHostProps) {
  const settings = useSettings(ringlySettings);
  const fetchStatus = useRpc(ringlyStatusRpc);
  const statusQuery = useQuery({
    queryKey: ["ringly", "status"],
    queryFn: () => fetchStatus({}),
  });

  const current = settings.status === "ready" ? settings.values : DEFAULT_RINGLY_CONFIG;
  const [agentId, setAgentId] = useState(current.orchestratorAgentId);
  const [sttModel, setSttModel] = useState(current.sttModelOverride);
  const [ttsSpeed, setTtsSpeed] = useState(String(current.ttsSpeed));
  const [extraPrompt, setExtraPrompt] = useState(current.systemPromptExtra);
  const [savedMsg, setSavedMsg] = useState<string | null>(null);

  useEffect(() => {
    if (settings.status !== "ready") return;
    setAgentId(settings.values.orchestratorAgentId);
    setSttModel(settings.values.sttModelOverride);
    setTtsSpeed(String(settings.values.ttsSpeed));
    setExtraPrompt(settings.values.systemPromptExtra);
  }, [settings]);

  const s = useMemo(() => {
    const base = theme.fontSize?.base ?? 14;
    const sm = theme.fontSize?.sm ?? 12;
    const lg = theme.fontSize?.lg ?? 16;
    return {
      root: { flex: 1, backgroundColor: theme.colors.surface0 },
      content: { padding: layout.compact ? 14 : 24, gap: 14 },
      title: { color: theme.colors.foreground, fontSize: lg, fontWeight: "700" as const },
      muted: { color: theme.colors.foregroundMuted, fontSize: sm },
      label: { color: theme.colors.foregroundMuted, fontSize: sm, marginBottom: 4 },
      input: {
        backgroundColor: theme.colors.surface1,
        borderColor: theme.colors.border,
        borderWidth: 1,
        borderRadius: 10,
        paddingHorizontal: 12,
        paddingVertical: 10,
        color: theme.colors.foreground,
        fontSize: base,
      },
      chipRow: { flexDirection: "row" as const, flexWrap: "wrap" as const, gap: 8 },
      chip: {
        backgroundColor: theme.colors.surface1,
        borderColor: theme.colors.border,
        borderWidth: 1,
        borderRadius: 9,
        paddingHorizontal: 11,
        paddingVertical: 7,
      },
      chipActive: {
        backgroundColor: SATURN_SOFT_TEAL,
        borderColor: SATURN_EMERALD,
        borderWidth: 1,
        borderRadius: 9,
        paddingHorizontal: 11,
        paddingVertical: 7,
      },
      chipText: { color: theme.colors.foreground, fontSize: sm },
      chipActiveText: { color: SATURN_EMERALD, fontSize: sm, fontWeight: "700" as const },
      btn: {
        backgroundColor: SATURN_EMERALD,
        borderRadius: 10,
        paddingHorizontal: 14,
        paddingVertical: 11,
        alignItems: "center" as const,
      },
      btnText: { color: SATURN_DARK_INK, fontSize: base, fontWeight: "700" as const },
      saved: { color: SATURN_EMERALD, fontSize: sm, fontWeight: "600" as const },
    };
  }, [theme, layout.compact]);

  const save = async () => {
    if (settings.status !== "ready") return;
    const parsedSpeed = Number(ttsSpeed);
    const ok = await settings.save(
      {
        ...settings.values,
        orchestratorAgentId: agentId.trim(),
        sttModelOverride: sttModel.trim() || "auto",
        ttsSpeed: Number.isFinite(parsedSpeed) ? Math.max(0.5, Math.min(2.0, parsedSpeed)) : 1.05,
        systemPromptExtra: extraPrompt,
      },
      settings.revision,
    );
    setSavedMsg(ok ? "Saved daemon speech settings." : "Save failed.");
    setTimeout(() => setSavedMsg(null), 2500);
  };

  const models = statusQuery.data?.availableSttModels ?? [];

  return (
    <ScrollView style={s.root} contentContainerStyle={s.content}>
      <Text style={s.title}>Ringly Daemon Speech Settings</Text>
      <Text style={s.muted}>
        Model, thinking level, speak rules, and ring tap remaps live on the main Ringly screen and sync live with the Ringly Android app.
      </Text>

      <View>
        <Text style={s.label}>Pinned orchestrator Agent ID (blank = automatic)</Text>
        <TextInput
          value={agentId}
          onChangeText={setAgentId}
          style={s.input}
          placeholder="Optional agent UUID"
          placeholderTextColor={theme.colors.foregroundMuted}
        />
      </View>

      <View>
        <Text style={s.label}>Local STT model override</Text>
        <View style={s.chipRow}>
          {[{ id: "auto", label: "Auto (Paseo setting)" }, ...models.filter((m) => m.downloaded)].map((opt) => (
            <Pressable
              key={opt.id}
              accessibilityRole="button"
              style={({ pressed }) => [
                sttModel === opt.id ? s.chipActive : s.chip,
                pressed && { opacity: 0.78, transform: [{ scale: 0.97 }] },
              ]}
              onPress={() => setSttModel(opt.id)}
            >
              <Text style={sttModel === opt.id ? s.chipActiveText : s.chipText}>{opt.label}</Text>
            </Pressable>
          ))}
        </View>
      </View>

      <View>
        <Text style={s.label}>Mac Kokoro TTS playback speed (0.5 – 2.0)</Text>
        <TextInput
          value={ttsSpeed}
          onChangeText={setTtsSpeed}
          style={s.input}
          placeholder="1.05"
          placeholderTextColor={theme.colors.foregroundMuted}
        />
      </View>

      <View>
        <Text style={s.label}>Extra orchestrator voice instructions</Text>
        <TextInput
          value={extraPrompt}
          onChangeText={setExtraPrompt}
          multiline
          style={[s.input, { minHeight: 76 }]}
          placeholder="Optional extra rules for spoken responses"
          placeholderTextColor={theme.colors.foregroundMuted}
        />
      </View>

      <Pressable
        accessibilityRole="button"
        style={({ pressed }) => [s.btn, pressed && { opacity: 0.82, transform: [{ scale: 0.98 }] }]}
        onPress={() => void save()}
      >
        <Text style={s.btnText}>Save Daemon Settings</Text>
      </Pressable>
      {savedMsg ? <Text style={s.saved}>{savedMsg}</Text> : null}
    </ScrollView>
  );
}
