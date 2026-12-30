/// <reference types="node" />
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { PaseoApi, PaseoAgentHandle, PaseoWorkspace } from "@getpaseo/client";
import { execCommand } from "@getpaseo/plugin/server";
import type {
  PaseoAccountOption,
  PaseoProjectOption,
  PermissionModeOption,
  RinglyConfig,
} from "../shared/contracts";
import { createLocalDaemonPool, type LocalDaemonClient } from "./local-daemon";
import { checkSpeechStatus, readDaemonConfig } from "./speech";
import {
  getOrchestratorLastActiveAt,
  getSavedOrchestratorAgentId,
  getSavedOrchestratorWorkspaceId,
  getSyncedSettings,
  isOrchestratorTurnInFlight,
  markOrchestratorTurnFinished,
  markOrchestratorTurnStarted,
  setSavedOrchestratorSession,
} from "./store";

export const RINGLY_ROLE_LABEL = "ringly.role";
export const RINGLY_ROLE_ORCHESTRATOR = "orchestrator";
const AGY_ACCOUNT_META_KEY = "antigravitly.agyAccountId";
const WEB_ACCOUNT_META_KEY = "antigravitly.webAccountId";
const DEFAULT_RINGLY_TITLE = "Ringly";

let localDaemonPool = createLocalDaemonPool();

export function disposeOrchestratorDaemonPool(): void {
  const pool = localDaemonPool;
  localDaemonPool = createLocalDaemonPool();
  void pool.stop().catch(() => undefined);
}

function paseoHome(): string {
  const configured = process.env.PASEO_HOME?.trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), ".paseo");
}

const SIGNED_IN_EMAIL_RE = /Signed in as\s+([^\s(]+@[^\s)]+)/i;

function displayHarnessName(provider: string): string {
  return provider.trim().toLowerCase() === "antigravitly" ? "gemini" : provider.trim();
}

function formatDisplayProviderSpec(spec: string): string {
  const trimmed = spec.trim();
  if (!trimmed) return trimmed;
  const slash = trimmed.indexOf("/");
  if (slash < 0) return displayHarnessName(trimmed);
  return `${displayHarnessName(trimmed.slice(0, slash))}${trimmed.slice(slash)}`;
}

async function detectHostSignedInEmail(): Promise<string | null> {
  // 1. Check Gemini CLI standard google_accounts.json if present (read-only, no tokens).
  try {
    const geminiAccounts = path.join(os.homedir(), ".gemini", "google_accounts.json");
    if (fs.existsSync(geminiAccounts)) {
      const parsed = JSON.parse(fs.readFileSync(geminiAccounts, "utf8")) as { active?: string };
      const email = parsed.active?.trim().toLowerCase();
      if (email && email.includes("@")) return email;
    }
  } catch {
    // Ignore missing/unreadable file.
  }

  // 2. Check read-only `agy login status` if Antigravity CLI is installed on the host.
  const candidates = [path.join(os.homedir(), ".local", "bin", "agy"), "agy"];
  for (const bin of candidates) {
    try {
      const res = await execCommand(bin, ["login", "status"], { timeout: 2500 });
      const combined = `${res.stdout ?? ""}\n${res.stderr ?? ""}`;
      const m = SIGNED_IN_EMAIL_RE.exec(combined);
      if (m?.[1]) return m[1].trim().toLowerCase();
    } catch {
      // Try next candidate.
    }
  }
  return null;
}

/**
 * Lists Paseo Google accounts (emails only, never touches tokens).
 * Uses Antigravitly multi-account metadata when present, and falls back to the
 * host's signed-in Antigravity/Gemini email for users without Antigravitly.
 */
export async function listPaseoAccounts(): Promise<PaseoAccountOption[]> {
  const root = path.join(paseoHome(), "plugin-data", "antigravitly");
  const accountsDir = path.join(root, "accounts");
  const out: PaseoAccountOption[] = [];

  if (fs.existsSync(accountsDir)) {
    let defaultWebId = "";
    let activeAgyId = "";
    try {
      const rawSettings = JSON.parse(fs.readFileSync(path.join(root, "settings.json"), "utf8")) as {
        defaultAccountId?: string;
        activeAgyAccountId?: string;
      };
      defaultWebId = rawSettings.defaultAccountId?.trim() ?? "";
      activeAgyId = rawSettings.activeAgyAccountId?.trim() ?? "";
    } catch {
      // Ignore missing settings.json.
    }

    try {
      for (const entry of fs.readdirSync(accountsDir)) {
        const file = path.join(accountsDir, entry, "account.json");
        if (!fs.existsSync(file)) continue;
        try {
          const parsed = JSON.parse(fs.readFileSync(file, "utf8")) as {
            id?: string;
            label?: string;
            email?: string;
          };
          const id = (parsed.id ?? entry).trim();
          if (!id) continue;
          const email = parsed.email?.trim() || undefined;
          const label = email || (parsed.label ?? id).trim();
          out.push({
            id,
            label,
            email,
            isDefaultAgy: id === activeAgyId,
            isDefaultWeb: id === defaultWebId,
          });
        } catch {
          // Ignore malformed entry.
        }
      }
    } catch {
      // Fall through to host email fallback.
    }
  }

  if (out.length > 0) {
    return out.sort((a, b) => (a.email ?? a.label).localeCompare(b.email ?? b.label));
  }

  // Fallback for users who do not use Antigravitly: show the host's signed-in email if available.
  const hostEmail = await detectHostSignedInEmail();
  if (hostEmail) {
    return [
      {
        id: "host-default",
        label: hostEmail,
        email: hostEmail,
        isDefaultAgy: true,
        isDefaultWeb: true,
      },
    ];
  }
  return [];
}

function accountMetadataKeyForProvider(providerSpec: string): string | null {
  const root = providerSpec.trim().split("/")[0]?.toLowerCase() ?? "";
  if (root === "antigravity") return AGY_ACCOUNT_META_KEY;
  if (root === "antigravitly" || root === "gemini") return WEB_ACCOUNT_META_KEY;
  return null;
}

const BASE_VOICE_PROMPT = [
  "You are Ringly, a concise hands-free voice orchestrator for Paseo controlled from the user's smart ring.",
  "Your reply will be read aloud into the user's earbuds immediately.",
  "Rules:",
  "- Use Paseo's native orchestration tools (list_hosts, list_agents, get_agent_activity, send_agent_prompt, create_agent, list_workspaces) and ringly_get_health whenever asked about agents, tasks, or ring health metrics.",
  "- Reply in 1 to 2 crisp, natural spoken sentences (under 35 words) unless asked for more detail. Plain speech only: NO markdown, NO code fences, NO bullet lists, NO file paths unless essential.",
  "- Match the language the user spoke (Italian or English).",
  "- State concrete agent names, status, and outcomes — never guess.",
].join("\n");

const FALLBACK_DEFAULT_MODELS: Record<string, string> = {
  antigravity: "antigravity/gemini-4-neon",
  antigravitly: "antigravitly/gemini-3-flash",
  codex: "codex/gpt-5.4-mini",
  claude: "claude/haiku",
  opencode: "opencode/default",
  pi: "pi/default",
};

async function resolveDefaultModelForProvider(paseo: PaseoApi, providerRoot: string): Promise<string> {
  const root = normalizeProviderRoot(providerRoot) || "antigravity";
  try {
    const res = await Promise.race([
      paseo.providers.listModels(root),
      new Promise<null>((resolve) => setTimeout(() => resolve(null), 4500)),
    ]);
    const list =
      (
        res as {
          models?: Array<{ id?: string; isDefault?: boolean }>;
        } | null
      )?.models ?? [];
    const chosen = list.find((m) => m?.isDefault && m.id?.trim()) ?? list.find((m) => m?.id?.trim());
    if (chosen?.id?.trim()) {
      const id = chosen.id.trim();
      return id.includes("/") ? id : `${root}/${id}`;
    }
  } catch {
    // Fall back to known default below.
  }
  return FALLBACK_DEFAULT_MODELS[root] ?? `${root}/default`;
}

/**
 * Guarantees @getpaseo/client's required "provider/model" format even on hosts with no
 * prior active agents or when a bare provider name was saved.
 */
export async function ensureProviderModelSpec(paseo: PaseoApi, rawSpec: string): Promise<string> {
  const trimmed = rawSpec.trim();
  if (!trimmed || trimmed === "auto") {
    return resolveDefaultModelForProvider(paseo, "antigravity");
  }
  const slash = trimmed.indexOf("/");
  if (slash > 0) {
    const root = normalizeProviderRoot(trimmed.slice(0, slash));
    const model = trimmed.slice(slash + 1).trim();
    if (root && model) return `${root}/${model}`;
  }
  return resolveDefaultModelForProvider(paseo, trimmed);
}

export async function resolveOrchestratorProvider(paseo: PaseoApi, config: RinglyConfig): Promise<string> {
  const configured = config.orchestratorProvider.trim();
  if (configured && configured !== "auto") {
    return ensureProviderModelSpec(paseo, configured);
  }

  // Prefer Paseo's own Voice Mode LLM setting if configured.
  const daemonCfg = readDaemonConfig();
  const llm = daemonCfg.features?.voiceMode?.llm;
  if (llm && typeof llm.provider === "string" && llm.provider.trim()) {
    const p = llm.provider.trim();
    const m = typeof llm.model === "string" && llm.model.trim() ? llm.model.trim() : "";
    return ensureProviderModelSpec(paseo, m && !p.includes("/") ? `${p}/${m}` : p);
  }

  // Prefer a provider that has a recent healthy agent (guarantees active login).
  try {
    const recent = await paseo.agents.list({ page: { limit: 15 } });
    const healthy = recent.entries.find(
      (e) =>
        !e.agent.archivedAt &&
        e.agent.status !== "error" &&
        e.agent.labels?.[RINGLY_ROLE_LABEL] !== RINGLY_ROLE_ORCHESTRATOR,
    );
    if (healthy) {
      const p = healthy.agent.provider;
      const m = healthy.agent.model;
      return ensureProviderModelSpec(paseo, m ? `${p}/${m}` : p);
    }
  } catch {
    // Fall through to provider catalog check.
  }

  // Pick fastest available installed provider and resolve a concrete provider/model ID.
  try {
    const available = await paseo.providers.listAvailable();
    const enabled = new Set(
      available.providers
        .filter((p) => p.available)
        .map((p) => p.provider),
    );
    if (enabled.has("antigravity")) return resolveDefaultModelForProvider(paseo, "antigravity");
    if (enabled.has("antigravitly")) return resolveDefaultModelForProvider(paseo, "antigravitly");
    if (enabled.has("codex")) return resolveDefaultModelForProvider(paseo, "codex");
    if (enabled.has("claude")) return resolveDefaultModelForProvider(paseo, "claude");
    if (enabled.has("opencode")) return resolveDefaultModelForProvider(paseo, "opencode");
    if (enabled.has("pi")) return resolveDefaultModelForProvider(paseo, "pi");
    const first = Array.from(enabled)[0];
    if (first) return resolveDefaultModelForProvider(paseo, first);
  } catch {
    // Fall through to safe default.
  }
  return resolveDefaultModelForProvider(paseo, "antigravity");
}

async function resolveLiveHandle(paseo: PaseoApi, agentId: string): Promise<PaseoAgentHandle | null> {
  if (!agentId.trim()) return null;
  try {
    const handle = paseo.agents.ref(agentId.trim());
    const result = await handle.refresh();
    if (!result?.agent || result.agent.archivedAt || result.agent.status === "error") return null;
    return handle;
  } catch {
    return null;
  }
}

export interface ProviderModelEntry {
  id: string;
  label: string;
  provider: string;
  thinkingOptions?: Array<{ id: string; label: string }>;
  defaultThinkingOptionId?: string;
  modeOptions?: PermissionModeOption[];
}

interface RawProviderMode {
  id: string;
  label: string;
  permissionTier?: string;
  isUnattended?: boolean;
}

const DEFAULT_FULL_ACCESS_OPTION: PermissionModeOption = {
  id: "full_access",
  label: "Full access",
  isFullAccess: true,
};

const FALLBACK_PROVIDER_MODES: Record<string, RawProviderMode[]> = {
  claude: [
    { id: "bypassPermissions", label: "Bypass", permissionTier: "dangerous", isUnattended: true },
    { id: "auto", label: "Auto mode", permissionTier: "moderate" },
    { id: "acceptEdits", label: "Accept File Edits", permissionTier: "moderate" },
    { id: "default", label: "Always Ask", permissionTier: "safe" },
    { id: "plan", label: "Plan Mode", permissionTier: "planning" },
  ],
  codex: [
    { id: "full-access", label: "Full Access", permissionTier: "dangerous", isUnattended: true },
    { id: "auto", label: "Default Permissions", permissionTier: "moderate" },
    { id: "auto-review", label: "Auto-review", permissionTier: "moderate" },
  ],
  antigravity: [
    { id: "full-access", label: "Full access", permissionTier: "dangerous", isUnattended: true },
    { id: "auto", label: "Auto", permissionTier: "dangerous", isUnattended: false },
    { id: "accept-edits", label: "Accept edits", permissionTier: "moderate" },
    { id: "default", label: "Default", permissionTier: "safe" },
    { id: "plan", label: "Plan", permissionTier: "safe" },
  ],
  antigravitly: [
    { id: "full-access", label: "Full access", permissionTier: "dangerous", isUnattended: true },
    { id: "agent", label: "Ask before edits", permissionTier: "moderate" },
    { id: "chat", label: "Chat only", permissionTier: "safe" },
  ],
  opencode: [
    { id: "build", label: "Build", permissionTier: "moderate" },
    { id: "plan", label: "Plan", permissionTier: "planning" },
  ],
  pi: [],
};

function normalizeProviderRoot(providerSpec: string): string {
  const root = providerSpec.trim().split("/")[0]?.toLowerCase() ?? "";
  return root === "gemini" ? "antigravitly" : root;
}

function pickFullAccessNativeMode(providerRoot: string, rawModes: readonly RawProviderMode[]): RawProviderMode | null {
  if (!rawModes.length) return null;
  const unattended = rawModes.find((m) => m.isUnattended === true);
  if (unattended) return unattended;
  const namedFull = rawModes.find((m) => /(?:^|[-_])(full[-_]?access|bypass|yolo|unrestricted)/i.test(m.id));
  if (namedFull) return namedFull;
  const dangerous = rawModes.find((m) => m.permissionTier === "dangerous");
  if (dangerous) return dangerous;
  if (providerRoot === "opencode") {
    return rawModes.find((m) => m.id === "build") ?? rawModes[0] ?? null;
  }
  return rawModes.find((m) => m.permissionTier !== "planning") ?? rawModes[0] ?? null;
}

function buildProviderModeOptions(providerRoot: string, rawModes: readonly RawProviderMode[]): PermissionModeOption[] {
  const nativeFull = pickFullAccessNativeMode(providerRoot, rawModes);
  const fullLabel = (() => {
    if (!nativeFull) return "Full access";
    const clean = nativeFull.label.trim();
    if (!clean || /^full[\s_-]*access$/i.test(clean)) return "Full access";
    return `Full access (${clean})`;
  })();

  const out: PermissionModeOption[] = [{ id: "full_access", label: fullLabel, isFullAccess: true }];
  const seen = new Set<string>(["full_access"]);

  for (const m of rawModes) {
    const id = m.id.trim();
    if (!id || seen.has(id)) continue;
    // OpenCode's `build` is interactive unless auto_accept is enabled, so keep `build` selectable separately.
    if (nativeFull && m.id === nativeFull.id && providerRoot !== "opencode") continue;
    seen.add(id);
    const label =
      providerRoot === "opencode" && id === "build"
        ? "Build (ask)"
        : m.label.trim() || id;
    out.push({ id, label });
  }
  return out;
}

async function listProviderModesSafe(paseo: PaseoApi, providerRoot: string): Promise<RawProviderMode[]> {
  const fallback = FALLBACK_PROVIDER_MODES[providerRoot] ?? [];
  if (!providerRoot) return fallback;
  try {
    const res = await Promise.race([
      paseo.providers.listModes(providerRoot),
      new Promise<null>((resolve) => setTimeout(() => resolve(null), 3500)),
    ]);
    const list = (res?.modes ?? [])
      .filter((m): m is RawProviderMode => typeof m?.id === "string" && m.id.trim().length > 0)
      .map((m) => ({
        id: m.id.trim(),
        label: (m.label || m.id).trim(),
        permissionTier: m.permissionTier,
        isUnattended: m.isUnattended,
      }));
    return list.length > 0 ? list : fallback;
  } catch {
    return fallback;
  }
}

async function resolveProviderModeForSpec(
  paseo: PaseoApi,
  providerSpec: string,
  requestedMode?: string,
): Promise<{ modeId?: string; providerOptions?: Record<string, unknown> }> {
  const providerRoot = normalizeProviderRoot(providerSpec);
  const rawModes = await listProviderModesSafe(paseo, providerRoot);
  const nativeFull = pickFullAccessNativeMode(providerRoot, rawModes);
  const trimmed = requestedMode?.trim() ?? "";
  const lower = trimmed.toLowerCase();

  const wantFullAccess = !trimmed || lower === "full_access" || lower === "auto";
  if (wantFullAccess) {
    return {
      modeId: nativeFull?.id,
      ...(providerRoot === "opencode" ? { providerOptions: { auto_accept: true } } : {}),
    };
  }

  const matched = rawModes.find((m) => m.id === trimmed || m.id.toLowerCase() === lower);
  if (matched) {
    const isNativeFull = Boolean(nativeFull && matched.id === nativeFull.id && providerRoot !== "opencode");
    return {
      modeId: matched.id,
      ...(providerRoot === "opencode" ? { providerOptions: { auto_accept: isNativeFull } } : {}),
    };
  }

  // Switching harnesses invalidates another harness's specific modeId; default safely to Full access.
  return {
    modeId: nativeFull?.id,
    ...(providerRoot === "opencode" ? { providerOptions: { auto_accept: true } } : {}),
  };
}

export async function listAvailableProjects(paseo: PaseoApi): Promise<PaseoProjectOption[]> {
  const out: PaseoProjectOption[] = [];
  const seen = new Set<string>();
  const add = (p: PaseoProjectOption) => {
    const cleanPath = p.path.trim() || "/";
    if (seen.has(cleanPath)) return;
    seen.add(cleanPath);
    out.push({ id: p.id, name: p.name.trim() || cleanPath, path: cleanPath });
  };

  try {
    const res = await paseo.projects.list();
    for (const p of res.projects ?? []) {
      const rootPath = p.projectRootPath?.trim();
      if (!rootPath) continue;
      const name = p.projectCustomName?.trim() || p.projectDisplayName?.trim() || rootPath;
      add({ id: p.projectId, name, path: rootPath });
    }
  } catch {
    // Fall back to root entry below.
  }

  // Always guarantee "/" exists as the default option at the top.
  if (!seen.has("/")) {
    out.unshift({ id: "root", name: "/", path: "/" });
  } else {
    const idx = out.findIndex((p) => p.path === "/");
    if (idx > 0) {
      const [rootItem] = out.splice(idx, 1);
      if (rootItem) out.unshift(rootItem);
    }
  }
  return out;
}

export async function listAvailableModels(
  paseo: PaseoApi,
  config: RinglyConfig,
): Promise<{
  defaultProvider: string;
  models: ProviderModelEntry[];
  providerModes: Record<string, PermissionModeOption[]>;
  accounts: PaseoAccountOption[];
  projects: PaseoProjectOption[];
  hasServerStt: boolean;
  hasServerTts: boolean;
}> {
  const defaultProvider = await resolveOrchestratorProvider(paseo, config);
  const seen = new Set<string>();
  const models: ProviderModelEntry[] = [];
  const providerModes: Record<string, PermissionModeOption[]> = {};

  const pushModel = (entry: ProviderModelEntry) => {
    const key = entry.id.trim();
    if (!key || seen.has(key)) return;
    seen.add(key);
    models.push({ ...entry, id: key });
  };

  pushModel({
    id: "auto",
    label: `Auto (${formatDisplayProviderSpec(defaultProvider)})`,
    provider: "auto",
    thinkingOptions: [
      { id: "auto", label: "Auto" },
      { id: "low", label: "Low" },
      { id: "medium", label: "Medium" },
      { id: "high", label: "High" },
      { id: "xhigh", label: "Extra High" },
    ],
    defaultThinkingOptionId: "auto",
    modeOptions: [DEFAULT_FULL_ACCESS_OPTION],
  });

  try {
    const avail = await paseo.providers.listAvailable();
    const enabled = avail.providers.filter((p) => p.available).map((p) => p.provider);
    await Promise.all(
      enabled.map(async (prov) => {
        const displayProv = displayHarnessName(prov);
        const provRoot = normalizeProviderRoot(prov);
        const [modelsRes, rawModes] = await Promise.all([
          Promise.race([
            paseo.providers.listModels(prov),
            new Promise<null>((resolve) => setTimeout(() => resolve(null), 4500)),
          ]).catch(() => null),
          listProviderModesSafe(paseo, provRoot),
        ]);
        const modeOptions = buildProviderModeOptions(provRoot, rawModes);
        providerModes[prov] = modeOptions;
        providerModes[displayProv] = modeOptions;

        const list =
          (
            modelsRes as {
              models?: Array<{
                id?: string;
                label?: string;
                name?: string;
                thinkingOptions?: Array<{ id?: string; label?: string }>;
                defaultThinkingOptionId?: string;
              }>;
            } | null
          )?.models ?? [];
        for (const m of list.slice(0, 14)) {
          if (!m?.id) continue;
          const fullId = m.id.includes("/") ? m.id : `${prov}/${m.id}`;
          const label = m.label || m.name || fullId;
          const thinkingOptions = (m.thinkingOptions ?? [])
            .filter((t): t is { id: string; label?: string } => typeof t?.id === "string" && t.id.length > 0)
            .map((t) => ({ id: t.id, label: t.label || t.id }));
          pushModel({
            id: fullId,
            label: `${displayProv}: ${label}`,
            provider: displayProv,
            thinkingOptions: thinkingOptions.length ? thinkingOptions : undefined,
            defaultThinkingOptionId: m.defaultThinkingOptionId,
            modeOptions,
          });
        }
        if (list.length === 0) {
          pushModel({ id: prov, label: `${displayProv} (default)`, provider: displayProv, modeOptions });
        }
      }),
    );
  } catch {
    // Keep default options.
  }

  // Ensure resolved default model inherits its real thinking & permission mode options onto the "auto" row.
  const defaultEntry = models.find((m) => m.id === defaultProvider);
  const defaultRoot = normalizeProviderRoot(defaultProvider);
  const defaultModes = defaultEntry?.modeOptions ?? providerModes[defaultRoot];
  if (models[0]?.id === "auto") {
    if (defaultEntry?.thinkingOptions?.length) {
      models[0].thinkingOptions = defaultEntry.thinkingOptions;
      models[0].defaultThinkingOptionId = defaultEntry.defaultThinkingOptionId;
    }
    if (defaultModes?.length) {
      models[0].modeOptions = defaultModes;
    }
  }

  const [accounts, projects, speech] = await Promise.all([
    listPaseoAccounts(),
    listAvailableProjects(paseo),
    checkSpeechStatus(config.sttModelOverride),
  ]);
  return {
    defaultProvider,
    models,
    providerModes,
    accounts,
    projects,
    hasServerStt: speech.stt.ok,
    hasServerTts: speech.tts.ok,
  };
}

function matchesProviderSpec(agent: { provider?: string; model?: string | null }, spec: string): boolean {
  const trimmed = spec.trim();
  if (!trimmed || trimmed === "auto") return true;
  const [reqProv, ...rest] = trimmed.split("/");
  const reqModel = rest.join("/");
  if (agent.provider !== reqProv) return false;
  if (!reqModel) return true;
  return agent.model === reqModel;
}

function matchesAccountSpec(
  agent: { provider?: string; metadata?: Record<string, unknown> },
  accountId: string,
): boolean {
  if (!accountId) return true;
  const metaKey = accountMetadataKeyForProvider(agent.provider ?? "");
  if (!metaKey) return true;
  const cur = typeof agent.metadata?.[metaKey] === "string" ? (agent.metadata[metaKey] as string).trim() : "";
  return cur === accountId;
}

function normalizeThinkingLevel(raw?: string): string | undefined {
  const trimmed = raw?.trim().toLowerCase() ?? "";
  if (!trimmed || trimmed === "auto" || trimmed === "default") return undefined;
  return trimmed;
}

async function syncThinkingOnHandle(handle: PaseoAgentHandle, thinkingOptionId?: string): Promise<void> {
  if (!thinkingOptionId) return;
  try {
    const snap = await handle.refresh().catch(() => null);
    if (snap?.agent?.thinkingOptionId === thinkingOptionId) return;
    await handle.setOptions({ thinkingOptionId });
  } catch {
    // Provider may not support live thinkingOptionId switch; keep going cleanly.
  }
}

async function syncModeOnHandle(
  paseo: PaseoApi,
  handle: PaseoAgentHandle,
  requestedMode: string,
): Promise<void> {
  try {
    const snap = await handle.refresh().catch(() => null);
    const provider = snap?.agent?.provider;
    if (!provider) return;
    const resolved = await resolveProviderModeForSpec(paseo, provider, requestedMode);
    const currentModeId = snap.agent.currentModeId ?? snap.agent.runtimeInfo?.modeId ?? null;
    if (resolved.modeId && currentModeId !== resolved.modeId) {
      await localDaemonPool
        .call((daemon) => daemon.setAgentMode(handle.id, resolved.modeId!), 8_000)
        .catch(() => undefined);
    }
    if (resolved.providerOptions && Object.keys(resolved.providerOptions).length > 0) {
      await handle.setOptions(resolved.providerOptions).catch(() => undefined);
    }
  } catch {
    // Provider may not support live mode switching; proceed cleanly.
  }
}

function matchesProjectPath(agent: { cwd?: string | null }, targetPath: string): boolean {
  const wanted = targetPath.trim() || "/";
  const actual = (agent.cwd ?? "").trim() || "/";
  return actual === wanted;
}

export async function archiveIdleOrchestratorIfExpired(paseo: PaseoApi): Promise<boolean> {
  const synced = getSyncedSettings();
  const timeoutMin = synced.paseoAutoArchiveMin ?? 0;
  if (timeoutMin <= 0 || isOrchestratorTurnInFlight()) return false;

  const agentId = getSavedOrchestratorAgentId();
  const workspaceId = getSavedOrchestratorWorkspaceId();
  const lastFinished = getOrchestratorLastActiveAt();
  if (!agentId || lastFinished <= 0) return false;

  const elapsedMs = Date.now() - lastFinished;
  if (elapsedMs < timeoutMin * 60_000) return false;

  // Check if agent is still mid-turn or already archived.
  try {
    const snap = await paseo.agents.ref(agentId).refresh().catch(() => null);
    if (!snap?.agent || snap.agent.archivedAt) {
      setSavedOrchestratorSession(null, null);
      return false;
    }
    if (snap.agent.status === "running") {
      // Still active — defer archiving until idle.
      return false;
    }
  } catch {
    setSavedOrchestratorSession(null, null);
    return false;
  }

  const action = synced.paseoAutoArchiveAction === "delete" ? "delete" : "archive";
  let handled = false;

  if (action === "delete") {
    // Hard-delete the agent via Paseo CLI, then archive its workspace shell if one was created.
    try {
      const cliArgs = process.env.PASEO_HOME?.trim()
        ? ["--home", process.env.PASEO_HOME.trim(), "agent", "delete", agentId]
        : ["agent", "delete", agentId];
      await execCommand("paseo", cliArgs, { timeout: 15_000 });
      handled = true;
    } catch {
      // Fall back to archive below if CLI is unavailable.
    }
    if (workspaceId) {
      try {
        await paseo.workspaces.archive(workspaceId, { force: true });
      } catch {
        // Ignore already-removed workspace.
      }
    }
  }

  if (!handled) {
    // Archive the agent BEFORE archiving the workspace so the old chat stays archived if the workspace is later restored.
    try {
      await paseo.agents.ref(agentId).archive();
      handled = true;
    } catch {
      // Ignore already-archived agent.
    }
    if (workspaceId) {
      try {
        await paseo.workspaces.archive(workspaceId, { force: true });
        handled = true;
      } catch {
        // Ignore already-archived workspace.
      }
    }
  }
  setSavedOrchestratorSession(null, null);
  return handled;
}

function workspaceMatchesProject(
  ws: { projectId?: string | null; projectRootPath?: string | null; workspaceDirectory?: string | null; projectName?: string | null },
  wantedProjectPath: string,
  projectId?: string,
): boolean {
  if (projectId && ws.projectId) {
    return ws.projectId === projectId;
  }
  const root = ws.projectRootPath?.trim() || ws.workspaceDirectory?.trim() || ws.projectName?.trim() || "/";
  return root === wantedProjectPath;
}

async function findActiveWorkspaceByTitle(
  paseo: PaseoApi,
  title: string,
  wantedProjectPath: string,
  projectId?: string,
): Promise<PaseoWorkspace | null> {
  try {
    const listed = await paseo.workspaces.list({
      ...(projectId ? { filter: { projectId } } : {}),
      page: { limit: 100 },
    });
    const matches = (listed.entries ?? []).filter(
      (ws) => ws.name.trim() === title && workspaceMatchesProject(ws, wantedProjectPath, projectId),
    );
    if (matches.length === 0) return null;
    const tagged = matches.find(
      (ws) => ws.metadata?.[RINGLY_ROLE_LABEL] === RINGLY_ROLE_ORCHESTRATOR,
    );
    return tagged ?? matches[0] ?? null;
  } catch (err) {
    console.error("[ringly] findActiveWorkspaceByTitle failed:", err);
    return null;
  }
}

async function collectWorkspaceArchivedAgentIds(
  daemon: LocalDaemonClient,
  workspaceId: string,
  seedIds: readonly string[],
): Promise<Set<string>> {
  const ids = new Set<string>(seedIds.filter(Boolean));
  let cursor: string | undefined;
  for (let page = 0; page < 4; page += 1) {
    const res = await daemon
      .fetchAgents({
        filter: { workspaceId, archivedOnly: true, includeBackground: false },
        page: { limit: 100, ...(cursor ? { cursor } : {}) },
      })
      .catch(() => null);
    if (!res || res.entries.length === 0) break;
    for (const entry of res.entries) {
      if (entry.agent.archivedAt) ids.add(entry.agent.id);
    }
    if (!res.pageInfo?.hasMore || !res.pageInfo.nextCursor) break;
    cursor = res.pageInfo.nextCursor;
  }
  return ids;
}

interface ArchivedWorkspaceCandidate {
  workspaceId: string;
  previouslyArchivedAgentIds: Set<string>;
}

async function findAndRestoreArchivedWorkspace(
  title: string,
  wantedProjectPath: string,
  projectId?: string,
): Promise<ArchivedWorkspaceCandidate | null> {
  try {
    return await localDaemonPool.call(async (daemon) => {
      let before: { archivedAt: string; workspaceId: string } | undefined;
      const matches: Array<{
        workspaceId: string;
        hasAgents: boolean;
        agentIds: string[];
      }> = [];

      for (let page = 0; page < 3; page += 1) {
        const res = await daemon.listArchivedWorkspaces({
          limit: 50,
          query: title,
          includeBackground: false,
          ...(before ? { before } : {}),
        });
        for (const ws of res.workspaces ?? []) {
          if (ws.name.trim() !== title) continue;
          if (!workspaceMatchesProject(ws, wantedProjectPath, projectId)) continue;
          matches.push({
            workspaceId: ws.workspaceId,
            hasAgents: (ws.agents?.length ?? 0) > 0,
            agentIds: (ws.agents ?? []).map((a) => a.id),
          });
        }
        const last = res.workspaces?.[res.workspaces.length - 1];
        if (!res.hasMore || !last) break;
        before = { archivedAt: last.archivedAt, workspaceId: last.workspaceId };
      }

      // Prefer the newest archived workspace that already holds past sessions over empty tombstones.
      const chosen = matches.find((m) => m.hasAgents) ?? matches[0];
      if (!chosen) return null;

      const previouslyArchivedAgentIds = await collectWorkspaceArchivedAgentIds(
        daemon,
        chosen.workspaceId,
        chosen.agentIds,
      );

      try {
        await daemon.restoreWorkspace(chosen.workspaceId);
      } catch {
        await daemon.undoWorkspaceArchive(chosen.workspaceId);
      }

      return {
        workspaceId: chosen.workspaceId,
        previouslyArchivedAgentIds,
      };
    }, 20_000);
  } catch {
    return null;
  }
}

async function reArchiveRestoredOldAgents(
  workspaceId: string,
  previouslyArchivedAgentIds: Set<string>,
  keepActiveAgentId: string,
): Promise<void> {
  if (previouslyArchivedAgentIds.size === 0) return;
  try {
    await localDaemonPool.call(async (daemon) => {
      const res = await daemon
        .fetchAgents({
          filter: { workspaceId, includeBackground: false },
          page: { limit: 100 },
        })
        .catch(() => null);
      const toArchive = (res?.entries ?? [])
        .map((e) => e.agent)
        .filter((a) => !a.archivedAt && a.id !== keepActiveAgentId && previouslyArchivedAgentIds.has(a.id))
        .map((a) => a.id);

      await Promise.allSettled(toArchive.map((id) => daemon.archiveAgent(id)));
    }, 15_000);
  } catch {
    // Non-fatal: new session is already created in the restored workspace.
  }
}

function isWorkspaceMissingError(err: unknown): boolean {
  const msg = (err instanceof Error ? err.message : String(err)).toLowerCase();
  return msg.includes("not found") || msg.includes("archived") || msg.includes("does not exist");
}

export async function createAgentInRinglyWorkspace(params: {
  paseo: PaseoApi;
  workspaceTitle?: string;
  agentTitle?: string;
  wantedProjectPath: string;
  projectId?: string;
  provider: string;
  modeId?: string;
  providerOptions?: Record<string, unknown>;
  thinkingOptionId?: string;
  systemPrompt?: string;
  agentMetadata?: Record<string, string>;
}): Promise<{ agent: PaseoAgentHandle; workspaceId: string | null; reused: "active" | "restored" | "created" | "direct" }> {
  const wsTitle = params.workspaceTitle?.trim() || DEFAULT_RINGLY_TITLE;
  const agTitle = params.agentTitle?.trim() || DEFAULT_RINGLY_TITLE;
  const agentCreatePayload = {
    title: agTitle,
    config: {
      provider: params.provider,
      ...(params.modeId ? { modeId: params.modeId } : {}),
      ...(params.thinkingOptionId ? { thinkingOptionId: params.thinkingOptionId } : {}),
      ...(params.providerOptions ? { options: params.providerOptions } : {}),
      ...(params.systemPrompt ? { systemPrompt: params.systemPrompt } : {}),
    },
    labels: {
      [RINGLY_ROLE_LABEL]: RINGLY_ROLE_ORCHESTRATOR,
    },
    ...(params.agentMetadata ? { metadata: params.agentMetadata } : {}),
  };

  // 4a. Reuse an existing active "Ringly" workspace in this project if one is open.
  const activeWs = await findActiveWorkspaceByTitle(
    params.paseo,
    wsTitle,
    params.wantedProjectPath,
    params.projectId,
  );
  if (activeWs) {
    try {
      const wsHandle = params.paseo.workspaces.ref(activeWs);
      const created = await wsHandle.agents.create(agentCreatePayload);
      return { agent: created, workspaceId: activeWs.id, reused: "active" };
    } catch (err) {
      console.error("[ringly] agents.create in active workspace failed:", activeWs.id, err);
      // Do not spawn duplicate workspaces on provider/session errors; only retry if the workspace disappeared.
      if (!isWorkspaceMissingError(err)) throw err;
    }
  }

  // 4b. Reuse an archived "Ringly" workspace in this project so all Ringly chats stay in one workspace.
  const restored = await findAndRestoreArchivedWorkspace(
    wsTitle,
    params.wantedProjectPath,
    params.projectId,
  );
  if (restored) {
    try {
      const wsHandle = params.paseo.workspaces.ref(restored.workspaceId);
      // Create the new session BEFORE re-archiving cascade-unarchived old chats so the workspace never hits 0 active tabs.
      const created = await wsHandle.agents.create(agentCreatePayload);
      await reArchiveRestoredOldAgents(
        restored.workspaceId,
        restored.previouslyArchivedAgentIds,
        created.id,
      );
      await wsHandle
        .setMetadata({ [RINGLY_ROLE_LABEL]: RINGLY_ROLE_ORCHESTRATOR })
        .catch(() => undefined);
      return { agent: created, workspaceId: restored.workspaceId, reused: "restored" };
    } catch (err) {
      console.error("[ringly] agents.create in restored workspace failed:", restored.workspaceId, err);
      // Roll back the restored workspace so failed turns never leave empty duplicate workspaces behind.
      await params.paseo.workspaces.archive(restored.workspaceId, { force: true }).catch(() => undefined);
      if (!isWorkspaceMissingError(err)) throw err;
    }
  }

  // 4c. No active or archived "Ringly" workspace exists in this project — create a new one.
  let createdWs: Awaited<ReturnType<PaseoApi["workspaces"]["create"]>> | null = null;
  try {
    createdWs = await params.paseo.workspaces.create({
      title: wsTitle,
      source: {
        kind: "directory",
        path: params.wantedProjectPath,
        ...(params.projectId ? { projectId: params.projectId } : {}),
      },
      metadata: {
        [RINGLY_ROLE_LABEL]: RINGLY_ROLE_ORCHESTRATOR,
      },
    });
  } catch (err) {
    console.error("[ringly] workspaces.create failed, falling back to direct agent create:", err);
    const created = await params.paseo.agents.create({
      cwd: params.wantedProjectPath,
      ...agentCreatePayload,
    });
    return { agent: created, workspaceId: null, reused: "direct" };
  }

  try {
    const created = await createdWs.agents.create(agentCreatePayload);
    return { agent: created, workspaceId: createdWs.id, reused: "created" };
  } catch (err) {
    console.error("[ringly] agents.create in new workspace failed:", createdWs.id, err);
    await params.paseo.workspaces.archive(createdWs.id, { force: true }).catch(() => undefined);
    throw err;
  }
}

export async function ensureOrchestratorAgent(
  paseo: PaseoApi,
  config: RinglyConfig,
  targetAgentId?: string,
  modelOverride?: string,
  thinkingOverride?: string,
  accountOverride?: string,
  modeOverride?: string,
): Promise<PaseoAgentHandle> {
  const synced = getSyncedSettings();
  const wantedModel = modelOverride?.trim() && modelOverride.trim() !== "auto" ? modelOverride.trim() : "";
  const rawAcc = accountOverride?.trim() ?? "";
  const wantedAccount = rawAcc && rawAcc !== "auto" && rawAcc !== "host-default" ? rawAcc : "";
  const wantedProjectPath = synced.paseoProjectPath?.trim() || "/";
  const wantedThinking =
    normalizeThinkingLevel(thinkingOverride) ?? normalizeThinkingLevel(config.orchestratorThinkingLevel);
  const wantedMode =
    modeOverride?.trim() || synced.paseoPermissionMode?.trim() || config.orchestratorPermissionMode?.trim() || "full_access";

  // If the previous Ringly session expired past the countdown before this turn, archive it first
  // so this turn always opens a brand-new "Ringly" workspace + session rather than reusing it.
  await archiveIdleOrchestratorIfExpired(paseo).catch(() => false);

  // 1. Explicit per-turn override.
  if (targetAgentId?.trim()) {
    const explicit = await resolveLiveHandle(paseo, targetAgentId);
    if (explicit) {
      await syncThinkingOnHandle(explicit, wantedThinking);
      await syncModeOnHandle(paseo, explicit, wantedMode);
      return explicit;
    }
  }

  // 2. Settings pinned agent (when no per-turn model or account override).
  if (!wantedModel && !wantedAccount && config.orchestratorAgentId.trim()) {
    const pinned = await resolveLiveHandle(paseo, config.orchestratorAgentId);
    if (pinned) {
      await syncThinkingOnHandle(pinned, wantedThinking);
      await syncModeOnHandle(paseo, pinned, wantedMode);
      return pinned;
    }
  }

  // 3. Previously active Ringly orchestrator agent (reuse only if still unarchived & matching project/model/account).
  const savedId = getSavedOrchestratorAgentId();
  if (savedId) {
    const saved = await resolveLiveHandle(paseo, savedId);
    if (saved) {
      const snap = await saved.refresh().catch(() => null);
      if (
        snap?.agent &&
        snap.agent.title === "Ringly" &&
        matchesProjectPath(snap.agent, wantedProjectPath) &&
        (!wantedModel || matchesProviderSpec(snap.agent, wantedModel)) &&
        matchesAccountSpec(snap.agent, wantedAccount)
      ) {
        await syncThinkingOnHandle(saved, wantedThinking);
        await syncModeOnHandle(paseo, saved, wantedMode);
        return saved;
      }
    } else {
      // Was manually archived or deleted — never unarchive; clear saved session so a new one opens.
      setSavedOrchestratorSession(null, null);
    }
  }

  // 4. Open a new "Ringly" session inside an existing active/archived "Ringly" workspace (or create one if none exists).
  const provider = wantedModel
    ? await ensureProviderModelSpec(paseo, wantedModel)
    : await resolveOrchestratorProvider(paseo, config);
  const effectiveThinking = wantedThinking ?? (provider.startsWith("antigravity") ? "low" : undefined);
  const resolvedMode = await resolveProviderModeForSpec(paseo, provider, wantedMode);
  const systemPrompt = config.systemPromptExtra.trim()
    ? `${BASE_VOICE_PROMPT}\n\nAdditional user instructions:\n${config.systemPromptExtra.trim()}`
    : BASE_VOICE_PROMPT;

  const metaKey = wantedAccount ? accountMetadataKeyForProvider(provider) : null;
  const agentMetadata = metaKey ? { [metaKey]: wantedAccount } : undefined;

  let projectId: string | undefined;
  try {
    const projects = await paseo.projects.list();
    const match = (projects.projects ?? []).find((p) => p.projectRootPath?.trim() === wantedProjectPath);
    if (match?.projectId) projectId = match.projectId;
  } catch {
    // Proceed with directory path directly.
  }

  const { agent: created, workspaceId } = await createAgentInRinglyWorkspace({
    paseo,
    wantedProjectPath,
    projectId,
    provider,
    modeId: resolvedMode.modeId,
    providerOptions: resolvedMode.providerOptions,
    thinkingOptionId: effectiveThinking,
    systemPrompt,
    agentMetadata,
  });
  setSavedOrchestratorSession(created.id, workspaceId);
  return created;
}

function extractAssistantTextFromTimeline(items: unknown[]): string {
  for (let i = items.length - 1; i >= 0; i -= 1) {
    const item = items[i] as Record<string, unknown> | undefined;
    if (!item) continue;
    if (item.type === "assistant_message" && typeof item.text === "string" && item.text.trim()) {
      return item.text.trim();
    }
    const content = item.content;
    if (typeof content === "string" && content.trim() && item.role === "assistant") {
      return content.trim();
    }
  }
  return "";
}

export async function runOrchestratorTurn(params: {
  paseo: PaseoApi;
  config: RinglyConfig;
  prompt: string;
  targetAgentId?: string;
  modelOverride?: string;
  thinkingOverride?: string;
  accountOverride?: string;
  modeOverride?: string;
}): Promise<{ agentId: string; replyText: string }> {
  const handle = await ensureOrchestratorAgent(
    params.paseo,
    params.config,
    params.targetAgentId,
    params.modelOverride,
    params.thinkingOverride,
    params.accountOverride,
    params.modeOverride,
  );
  markOrchestratorTurnStarted(handle.id);
  const res = await handle.run(params.prompt, { timeoutMs: 90_000 }).finally(() => {
    markOrchestratorTurnFinished(handle.id);
  });

  if (res.status === "error") {
    throw new Error(res.error ?? "Orchestrator agent failed.");
  }
  if (res.status === "permission") {
    return {
      agentId: handle.id,
      replyText: "An agent is waiting for your permission approval in Paseo.",
    };
  }
  if (res.status === "timeout") {
    return {
      agentId: handle.id,
      replyText: "The orchestrator is still working on that. Check Paseo or ask again in a moment.",
    };
  }

  let reply = res.lastMessage?.trim() ?? "";
  if (!reply) {
    try {
      const timeline = await handle.timeline.refetch({ direction: "tail", limit: 10, wholeTurns: true });
      const items = (timeline as { entries?: Array<{ item?: unknown }> }).entries?.map((e) => e.item) ?? [];
      reply = extractAssistantTextFromTimeline(items);
    } catch {
      // Fall back below.
    }
  }

  return {
    agentId: handle.id,
    replyText: reply || "Done.",
  };
}
