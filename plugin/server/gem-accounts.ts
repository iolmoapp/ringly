/// <reference types="node" />
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import type { GemAccountCatalog, GemAccountSyncBundle, GemModelEntry } from "../shared/contracts";

function paseoHome(): string {
  const configured = process.env.PASEO_HOME?.trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), ".paseo");
}

function gemHome(): string {
  const configured = process.env.GEM_HOME?.trim();
  return configured ? path.resolve(configured) : path.join(os.homedir(), ".gem");
}

function normalizeModels(rawList: unknown): GemModelEntry[] {
  if (!Array.isArray(rawList)) return [];
  const out: GemModelEntry[] = [];
  const seen = new Set<string>();
  for (const item of rawList) {
    if (!item || typeof item !== "object") continue;
    const rec = item as Record<string, unknown>;
    const id = String(rec.modeId ?? rec.id ?? "").trim();
    const title = String(rec.title ?? rec.name ?? "").trim();
    if (!id && !title) continue;
    const key = (id || title).toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    out.push({
      id: id || title.toLowerCase(),
      title: title || id,
      description: String(rec.description ?? title ?? id).trim() || title || id,
      mode_category: String(rec.mode_category ?? rec.category ?? "").trim(),
    });
  }
  return out;
}

function readAccountsInternal(includeSecrets: boolean): GemAccountSyncBundle[] {
  const byEmail = new Map<string, GemAccountSyncBundle>();

  // 1. Read connected Gemini Web accounts from Antigravitly plugin data (when installed).
  const agyRoot = path.join(paseoHome(), "plugin-data", "antigravitly");
  const agyAccountsDir = path.join(agyRoot, "accounts");
  let agyDefaultId = "";
  try {
    const rawSettings = JSON.parse(fs.readFileSync(path.join(agyRoot, "settings.json"), "utf8")) as {
      defaultAccountId?: string;
    };
    agyDefaultId = rawSettings.defaultAccountId?.trim() ?? "";
  } catch {
    // Optional settings.json
  }

  if (fs.existsSync(agyAccountsDir)) {
    let entries: string[] = [];
    try {
      entries = fs.readdirSync(agyAccountsDir);
    } catch {
      entries = [];
    }
    for (const entry of entries) {
      const accPath = path.join(agyAccountsDir, entry, "account.json");
      if (!fs.existsSync(accPath)) continue;
      try {
        const parsed = JSON.parse(fs.readFileSync(accPath, "utf8")) as {
          id?: string;
          email?: string;
          sessionDir?: string;
          availableModels?: unknown[];
        };
        const id = (parsed.id ?? entry).trim();
        const email = (parsed.email ?? "").trim().toLowerCase();
        if (!id || !email) continue;
        const sessionDir = parsed.sessionDir?.trim();
        if (!sessionDir) continue;
        const cookiePath = path.join(agyAccountsDir, entry, sessionDir, "cookie.txt");
        const statePath = path.join(agyAccountsDir, entry, sessionDir, "session_state.json");
        if (!fs.existsSync(cookiePath)) continue;
        const cookie = fs.readFileSync(cookiePath, "utf8").trim();
        if (!cookie) continue;

        let stateObj: Record<string, unknown> | undefined;
        try {
          if (fs.existsSync(statePath)) {
            stateObj = JSON.parse(fs.readFileSync(statePath, "utf8")) as Record<string, unknown>;
          }
        } catch {
          // Ignore malformed session_state.json
        }
        const authuser = String(stateObj?.authuser ?? "0").trim() || "0";
        const models = normalizeModels(stateObj?.available_models ?? parsed.availableModels);
        byEmail.set(email, {
          id,
          email,
          authuser,
          isDefault: id === agyDefaultId,
          source: "antigravitly",
          models,
          ...(includeSecrets ? { cookie, sessionState: stateObj } : {}),
        });
      } catch {
        // Skip malformed entry
      }
    }
  }

  // 2. Read standalone Gem CLI accounts (~/.gem/accounts/<slug>/ and legacy ~/.gem/cookie.txt).
  const gHome = gemHome();
  let gemDefaultId = "";
  try {
    const rawCfg = JSON.parse(fs.readFileSync(path.join(gHome, "config.json"), "utf8")) as {
      defaultAccountId?: string;
    };
    gemDefaultId = rawCfg.defaultAccountId?.trim() ?? "";
  } catch {
    // Optional config.json
  }

  const gemAccountsDir = path.join(gHome, "accounts");
  if (fs.existsSync(gemAccountsDir)) {
    let dirs: string[] = [];
    try {
      dirs = fs.readdirSync(gemAccountsDir);
    } catch {
      dirs = [];
    }
    for (const dir of dirs) {
      const cookiePath = path.join(gemAccountsDir, dir, "cookie.txt");
      const statePath = path.join(gemAccountsDir, dir, "session_state.json");
      if (!fs.existsSync(cookiePath) || !fs.existsSync(statePath)) continue;
      try {
        const cookie = fs.readFileSync(cookiePath, "utf8").trim();
        const stateObj = JSON.parse(fs.readFileSync(statePath, "utf8")) as Record<string, unknown>;
        const email = String(stateObj.email ?? "").trim().toLowerCase();
        if (!cookie || !email || byEmail.has(email)) continue;
        const id = `gem:${dir}`;
        byEmail.set(email, {
          id,
          email,
          authuser: String(stateObj.authuser ?? "0").trim() || "0",
          isDefault: id === gemDefaultId,
          source: "gem",
          models: normalizeModels(stateObj.available_models),
          ...(includeSecrets ? { cookie, sessionState: stateObj } : {}),
        });
      } catch {
        // Skip corrupt account folder
      }
    }
  }

  const legacyCookie = path.join(gHome, "cookie.txt");
  const legacyState = path.join(gHome, "session_state.json");
  if (fs.existsSync(legacyCookie) && fs.existsSync(legacyState)) {
    try {
      const cookie = fs.readFileSync(legacyCookie, "utf8").trim();
      const stateObj = JSON.parse(fs.readFileSync(legacyState, "utf8")) as Record<string, unknown>;
      const email = String(stateObj.email ?? "").trim().toLowerCase();
      if (cookie && email && !byEmail.has(email)) {
        byEmail.set(email, {
          id: "gem-local",
          email,
          authuser: String(stateObj.authuser ?? "0").trim() || "0",
          isDefault: byEmail.size === 0 || gemDefaultId === "gem-local",
          source: "gem",
          models: normalizeModels(stateObj.available_models),
          ...(includeSecrets ? { cookie, sessionState: stateObj } : {}),
        });
      }
    } catch {
      // Ignore corrupt legacy files
    }
  }

  const list = Array.from(byEmail.values());
  if (list.length > 0 && !list.some((a) => a.isDefault)) {
    list[0].isDefault = true;
  }
  return list.sort((a, b) =>
    a.isDefault !== b.isDefault ? (a.isDefault ? -1 : 1) : a.email.localeCompare(b.email),
  );
}

/** Safe metadata-only Gemini account list for Paseo UI client screens (zero cookies). */
export function listGemAccountCatalog(): GemAccountCatalog[] {
  return readAccountsInternal(false).map(({ id, email, authuser, isDefault, source, models }) => ({
    id,
    email,
    authuser,
    isDefault,
    source,
    models,
  }));
}

/**
 * Full account bundle for the user's paired Ringly Android device over Paseo's Noise NK E2EE tunnel.
 * Cookies are never logged or returned to browser UI screens; Android stores them in Keystore AES256-GCM.
 */
export function exportGemAccountsForPairedPhone(): GemAccountSyncBundle[] {
  return readAccountsInternal(true);
}
