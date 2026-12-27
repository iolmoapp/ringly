/// <reference types="node" />
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { ImportedMcpItem, ImportedSkillItem } from "../shared/contracts";

const MAX_SCAN_DEPTH = 3;
const SKIP_DIR_NAMES = new Set(["node_modules", ".git", ".hg", ".svn", "__pycache__"]);
const MAX_SKILL_CHARS = 4_000;

function paseoHome(): string {
  const configured = process.env.PASEO_HOME?.trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), ".paseo");
}

function readJsonSafe<T>(filePath: string): T | null {
  try {
    if (!fs.existsSync(filePath)) return null;
    return JSON.parse(fs.readFileSync(filePath, "utf8")) as T;
  } catch {
    return null;
  }
}

function isPluginInstalledAndEnabled(pluginId: string): boolean {
  const cfg = readJsonSafe<{
    pluginsEnabled?: boolean;
    plugins?: Record<string, { enabled?: boolean; path?: string }>;
  }>(path.join(paseoHome(), "config.json"));
  if (!cfg || cfg.pluginsEnabled === false) return false;
  const entry = cfg.plugins?.[pluginId];
  return Boolean(entry && entry.enabled !== false);
}

export function getInstalledCompanionPlugins(): {
  skillslyInstalled: boolean;
  mcpslyInstalled: boolean;
} {
  return {
    skillslyInstalled: isPluginInstalledAndEnabled("skillsly"),
    mcpslyInstalled: isPluginInstalledAndEnabled("mcpsly"),
  };
}

function expandHomePath(rawPath: string, fallback: string): string {
  const trimmed = rawPath.trim();
  if (!trimmed) return fallback;
  if (trimmed === "~") return os.homedir();
  if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
    return path.join(os.homedir(), trimmed.slice(2));
  }
  return trimmed;
}

function parseSkillFrontmatter(markdown: string): { name?: string; description?: string; body: string } {
  const match = markdown.match(/^\uFEFF?---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/);
  if (!match) return { body: markdown.trim() };
  const yaml = match[1] ?? "";
  const body = markdown.slice(match[0].length).trim();
  const lines = yaml.split(/\r?\n/);
  let name: string | undefined;
  let description: string | undefined;

  for (let i = 0; i < lines.length; i += 1) {
    const kv = lines[i]?.match(/^([A-Za-z0-9_-]+):\s*(.*)$/);
    if (!kv) continue;
    const key = kv[1]!.toLowerCase();
    const rawVal = kv[2]!.trim();
    if (key !== "name" && key !== "description") continue;
    if (rawVal === ">" || rawVal === "|-" || rawVal === "|" || rawVal === ">-") {
      const parts: string[] = [];
      while (i + 1 < lines.length && (/^\s+/.test(lines[i + 1]!) || lines[i + 1]!.trim() === "")) {
        i += 1;
        const p = lines[i]!.trim();
        if (p) parts.push(p);
      }
      const joined = parts.join(" ").replace(/\s+/g, " ").trim();
      if (key === "name" && joined) name = joined;
      if (key === "description" && joined) description = joined;
    } else if (rawVal) {
      const unquoted =
        (rawVal.startsWith('"') && rawVal.endsWith('"')) || (rawVal.startsWith("'") && rawVal.endsWith("'"))
          ? rawVal.slice(1, -1).trim()
          : rawVal;
      if (key === "name" && unquoted) name = unquoted;
      if (key === "description" && unquoted) description = unquoted;
    }
  }
  return { name, description, body };
}

/**
 * Explicit opt-in export of plain Markdown skills managed by Skillsly.
 * Only executes when the user explicitly clicks "Import from Paseo" on the phone
 * AND Skillsly is installed & enabled on this Paseo daemon. Never reads credentials.
 */
export function exportSkillsFromSkillsly(): { installed: boolean; skills: ImportedSkillItem[] } {
  if (!isPluginInstalledAndEnabled("skillsly")) {
    return { installed: false, skills: [] };
  }

  const defaultDir = path.join(os.homedir(), ".agents", "skills");
  const skillsDir = expandHomePath(process.env.SKILLSLY_DIR?.trim() ?? "", defaultDir);
  if (!fs.existsSync(skillsDir)) {
    return { installed: true, skills: [] };
  }

  const stateDoc = readJsonSafe<{ defaults?: Record<string, boolean> }>(
    path.join(paseoHome(), "plugin-data", "skillsly", "state.json"),
  );
  const defaultsMap = stateDoc?.defaults ?? {};

  const out: ImportedSkillItem[] = [];
  const seenNames = new Set<string>();
  const seenDirs = new Set<string>();

  function walk(dir: string, depth: number): void {
    if (depth > MAX_SCAN_DEPTH) return;
    let entries: fs.Dirent[];
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (entry.name.startsWith(".") || SKIP_DIR_NAMES.has(entry.name)) continue;
      const fullPath = path.join(dir, entry.name);
      let isDir = entry.isDirectory();
      if (entry.isSymbolicLink()) {
        try {
          isDir = fs.statSync(fullPath).isDirectory();
        } catch {
          continue;
        }
      }
      if (!isDir) continue;

      const skillFile = path.join(fullPath, "SKILL.md");
      if (fs.existsSync(skillFile)) {
        let realDir = fullPath;
        try {
          realDir = fs.realpathSync(fullPath);
        } catch {
          // Keep fullPath
        }
        if (seenDirs.has(realDir)) continue;
        seenDirs.add(realDir);

        try {
          const rawMd = fs.readFileSync(skillFile, "utf8");
          const parsed = parseSkillFrontmatter(rawMd);
          const name = (parsed.name || entry.name).trim();
          if (!name || seenNames.has(name.toLowerCase())) continue;
          seenNames.add(name.toLowerCase());
          // Exact Skillsly resolveDefault semantics: defaults[name] overrides skill.defaultEnabled (true).
          const enabled = typeof defaultsMap[name] === "boolean" ? defaultsMap[name]! : true;
          out.push({
            name,
            description: (parsed.description || "").slice(0, 400),
            content: (parsed.body || rawMd.trim()).slice(0, MAX_SKILL_CHARS),
            enabled,
          });
        } catch {
          // Skip unreadable SKILL.md
        }
      } else {
        walk(fullPath, depth + 1);
      }
    }
  }

  walk(skillsDir, 0);
  out.sort((a, b) => a.name.localeCompare(b.name));
  return { installed: true, skills: out };
}

function stripUrlSecrets(rawUrl: string): { cleanUrl: string; hadQuerySecret: boolean } {
  try {
    const u = new URL(rawUrl);
    let hadSecret = false;
    for (const key of Array.from(u.searchParams.keys())) {
      if (/(key|token|secret|auth|password|sig|bearer)/i.test(key)) {
        u.searchParams.delete(key);
        hadSecret = true;
      }
    }
    return { cleanUrl: u.toString(), hadQuerySecret: hadSecret };
  } catch {
    return { cleanUrl: rawUrl, hadQuerySecret: false };
  }
}

/**
 * Explicit opt-in export of non-secret remote HTTP/SSE MCP server definitions managed by MCPsly.
 * Only executes when the user explicitly clicks "Import from Paseo" on the phone
 * AND MCPsly is installed & enabled on this Paseo daemon.
 *
 * SECURITY: Strictly strips ALL headers, env vars, OAuth secrets, cookies, and query tokens.
 * Only non-secret remote endpoint metadata (name, transport, url, description, enabled, requiresAuth)
 * is returned; any auth token must be entered locally on the phone into Android Keystore.
 */
export function exportMcpsFromMcpsly(): {
  installed: boolean;
  servers: ImportedMcpItem[];
  skippedStdioCount: number;
} {
  if (!isPluginInstalledAndEnabled("mcpsly")) {
    return { installed: false, servers: [], skippedStdioCount: 0 };
  }

  const defaultPath = path.join(os.homedir(), ".agents", "mcps", "mcp.json");
  const configPath = expandHomePath(process.env.MCPSLY_CONFIG?.trim() ?? "", defaultPath);
  const doc = readJsonSafe<{
    mcpServers?: Record<string, Record<string, unknown>>;
    "mcp-servers"?: Record<string, Record<string, unknown>>;
  }>(configPath);
  if (!doc) {
    return { installed: true, servers: [], skippedStdioCount: 0 };
  }

  const stateDoc = readJsonSafe<{ defaults?: Record<string, boolean> }>(
    path.join(paseoHome(), "plugin-data", "mcpsly", "state.json"),
  );
  const defaultsMap = stateDoc?.defaults ?? {};

  const rawMap = doc.mcpServers ?? doc["mcp-servers"] ?? {};
  const servers: ImportedMcpItem[] = [];
  let skippedStdioCount = 0;

  for (const [name, raw] of Object.entries(rawMap)) {
    if (!name || name === "paseo" || !raw || typeof raw !== "object" || Array.isArray(raw)) continue;
    const rawUrl =
      typeof raw.url === "string"
        ? raw.url.trim()
        : typeof raw.serverUrl === "string"
          ? raw.serverUrl.trim()
          : "";
    if (!rawUrl) {
      if (typeof raw.command === "string" && raw.command.trim()) skippedStdioCount += 1;
      continue;
    }

    const transport: "http" | "sse" = raw.type === "sse" ? "sse" : "http";
    const { cleanUrl, hadQuerySecret } = stripUrlSecrets(rawUrl);
    if (!/^https?:\/\//i.test(cleanUrl)) continue;

    const hasHeaders = Boolean(raw.headers && typeof raw.headers === "object" && Object.keys(raw.headers).length > 0);
    const hasOAuth = Boolean(raw.oauth || raw.auth);
    // Exact MCPsly resolveDefault semantics: defaults[name] overrides raw.enabled !== false && raw.disabled !== true.
    const defaultEnabled = raw.enabled !== false && raw.disabled !== true;
    const enabled = typeof defaultsMap[name] === "boolean" ? defaultsMap[name]! : defaultEnabled;
    const description = typeof raw.description === "string" ? raw.description.trim().slice(0, 300) : "";

    servers.push({
      name,
      transport,
      url: cleanUrl,
      description,
      enabled,
      requiresAuth: hasHeaders || hasOAuth || hadQuerySecret,
    });
  }

  servers.sort((a, b) => a.name.localeCompare(b.name));
  return { installed: true, servers, skippedStdioCount };
}
