#!/usr/bin/env node
/**
 * Builds the embedded Android ARM64 Paseo daemon runtime for Ringly APK:
 *   1. Fetches Termux ARM64 `nodejs-lts` (Node 24 LTS), `git`, `bun`, `codex`, `opencode`, `ripgrep`,
 *      transitive shared libs, and `ca-certificates`.
 *   2. Fetches official Google Android ARM64 `agy` (Antigravity CLI) binary with SHA-512 verification.
 *   3. Performs exact same-length ELF `.dynstr` patching (`libfoo.so.X` -> `libfoo_X.so`, RUNPATH -> `$ORIGIN`,
 *      and `/data/data/com.termux/files/usr/bin/sh` -> `/system/bin/sh`) so all binaries run cleanly from
 *      Android's `nativeLibraryDir` under `targetSdk 35` W^X (`extractNativeLibs=true`).
 *   4. Bundles `@esbuild/android-arm64@0.25.12` as `libesbuild.so` and compiles tiny NDK C trampolines
 *      (`libnpm_bin.so`, `libnpx_bin.so`, `libpaseo_bin.so`, `libclaude_bin.so`, `libpi_bin.so`,
 *      `libgem_bin.so`, `libopencode_bin.so`) into `jniLibs/arm64-v8a/`.
 *   5. Verifies every ELF in `jniLibs/arm64-v8a/` has a 100% closed dependency graph with zero versioned `.so.X` refs.
 *   6. Packs pruned `@getpaseo/server@0.22.4` (with dynamic `$PASEO_HOME/host-name.txt` patch defaulting to `Local`),
 *      `@getpaseo/cli@0.22.4`, `npm`, `cert.pem`, pre-installed providers (`claude`, `opencode`, `pi`, `gem`),
 *      and pre-installed Paseo plugins (`ringly`, `antigravitly`) into
 *      `android/app/src/main/assets/paseo-daemon/runtime.tgz`.
 */
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REPO_ROOT = path.resolve(__dirname, "../..");
const ANDROID_DIR = path.join(REPO_ROOT, "android");
const JNI_DIR = path.join(ANDROID_DIR, "app/src/main/jniLibs/arm64-v8a");
const ASSETS_DAEMON_DIR = path.join(ANDROID_DIR, "app/src/main/assets/paseo-daemon");
const CACHE_DIR = path.join(os.tmpdir(), "ringly-embedded-paseo-cache");

const PASEO_VERSION = "0.22.4";
const ESBUILD_VERSION = "0.25.12";
const CLAUDE_CODE_VERSION = "2.1.112";
const PI_AGENT_VERSION = "0.73.1";
const AGY_MANIFEST_URL =
  "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json";

const TERMUX_BASE = "https://packages.termux.dev/apt/termux-main";
const TERMUX_PKGS = [
  "nodejs-lts",
  "libc++",
  "zlib",
  "openssl3",
  "openssl",
  "c-ares",
  "libicu",
  "libsqlite",
  "ca-certificates",
  "git",
  "libcurl",
  "libnghttp2",
  "libnghttp3",
  "libngtcp2",
  "libssh2",
  "liblzma",
  "zstd",
  "libexpat",
  "libiconv",
  "pcre2",
  "bun",
  "codex",
  "opencode",
  "ripgrep",
];

// Exact same-length SONAME/DT_NEEDED rewrites so every library ends in `.so` for Android jniLibs packaging.
const SONAME_MAP = {
  "libcrypto.so.4": "libcrypto_4.so",
  "libicudata.so.79": "libicudata_79.so",
  "libicui18n.so.79": "libicui18n_79.so",
  "libicuuc.so.79": "libicuuc_79.so",
  "libssl.so.4": "libssl_4.so",
  "libz.so.1": "libz_1.so",
  "libzstd.so.1": "libzstd_1.so",
};

const ANDROID_SYS_LIBS = new Set(["libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"]);

for (const [k, v] of Object.entries(SONAME_MAP)) {
  if (Buffer.byteLength(k) !== Buffer.byteLength(v)) {
    throw new Error(`SONAME_MAP length mismatch: ${k} (${k.length}) != ${v} (${v.length})`);
  }
}

function run(cmd, args, opts = {}) {
  return execFileSync(cmd, args, { stdio: "inherit", ...opts });
}

function findNdkBin(binName) {
  const sdk = process.env.ANDROID_HOME || path.join(os.homedir(), "Library/Android/sdk");
  const ndkRoot = path.join(sdk, "ndk");
  if (!fs.existsSync(ndkRoot)) throw new Error(`Android NDK not found under ${ndkRoot}`);
  const versions = fs.readdirSync(ndkRoot).sort().reverse();
  for (const ver of versions) {
    const prebuiltRoot = path.join(ndkRoot, ver, "toolchains/llvm/prebuilt");
    if (!fs.existsSync(prebuiltRoot)) continue;
    for (const host of fs.readdirSync(prebuiltRoot)) {
      const candidate = path.join(prebuiltRoot, host, "bin", binName);
      if (fs.existsSync(candidate)) return candidate;
    }
  }
  throw new Error(`NDK binary ${binName} not found under ${ndkRoot}`);
}

function fetchFile(url, dest) {
  if (fs.existsSync(dest) && fs.statSync(dest).size > 0) return;
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  run("curl", ["-fsSL", url, "-o", dest]);
}

function isElf64Aarch64(filePath) {
  const fd = fs.openSync(filePath, "r");
  const hdr = Buffer.alloc(20);
  try {
    if (fs.readSync(fd, hdr, 0, 20, 0) < 20) return false;
  } finally {
    fs.closeSync(fd);
  }
  // 0x7f ELF, class=2 (64-bit), e_machine=183 (EM_AARCH64)
  return (
    hdr[0] === 0x7f &&
    hdr[1] === 0x45 &&
    hdr[2] === 0x4c &&
    hdr[3] === 0x46 &&
    hdr[4] === 2 &&
    hdr.readUInt16LE(18) === 183
  );
}

function patchElfInPlace(filePath, { patchShell = false } = {}) {
  const buf = Buffer.from(fs.readFileSync(filePath));
  if (buf.length < 64 || buf[0] !== 0x7f || buf[1] !== 0x45 || buf[2] !== 0x4c || buf[3] !== 0x46 || buf[4] !== 2) {
    throw new Error(`Not a 64-bit ELF: ${filePath}`);
  }

  const e_shoff = Number(buf.readBigUInt64LE(40));
  const e_shentsize = buf.readUInt16LE(58);
  const e_shnum = buf.readUInt16LE(60);

  const sections = [];
  for (let i = 0; i < e_shnum; i += 1) {
    const off = e_shoff + i * e_shentsize;
    sections.push({
      sh_type: buf.readUInt32LE(off + 4),
      sh_offset: Number(buf.readBigUInt64LE(off + 24)),
      sh_size: Number(buf.readBigUInt64LE(off + 32)),
      sh_link: buf.readUInt32LE(off + 40),
    });
  }

  function readCStr(base, idx) {
    let end = base + idx;
    while (end < buf.length && buf[end] !== 0) end += 1;
    return { str: buf.subarray(base + idx, end).toString("utf8"), start: base + idx, len: end - (base + idx) };
  }

  function writePaddedCStr(start, origLen, replacement) {
    const repBuf = Buffer.from(replacement, "utf8");
    if (repBuf.length > origLen) {
      throw new Error(`Replacement "${replacement}" longer than original (${origLen}) in ${filePath}`);
    }
    repBuf.copy(buf, start);
    buf.fill(0, start + repBuf.length, start + origLen);
  }

  for (const sec of sections) {
    if (sec.sh_type !== 6) continue; // SHT_DYNAMIC
    const dynstrOff = sections[sec.sh_link].sh_offset;
    for (let pos = sec.sh_offset; pos < sec.sh_offset + sec.sh_size; pos += 16) {
      const d_tag = Number(buf.readBigInt64LE(pos));
      const d_val = Number(buf.readBigUInt64LE(pos + 8));
      if (d_tag === 0) break;
      if (d_tag === 1 || d_tag === 14) {
        // DT_NEEDED / DT_SONAME
        const { str, start, len } = readCStr(dynstrOff, d_val);
        if (SONAME_MAP[str]) {
          writePaddedCStr(start, len, SONAME_MAP[str]);
        }
      } else if (d_tag === 15 || d_tag === 29) {
        // DT_RPATH / DT_RUNPATH -> $ORIGIN
        const { str, start, len } = readCStr(dynstrOff, d_val);
        if (str.includes("com.termux")) {
          writePaddedCStr(start, len, "$ORIGIN");
        }
      }
    }
  }

  if (patchShell) {
    const needle = Buffer.from("/data/data/com.termux/files/usr/bin/sh\0", "utf8");
    const repl = Buffer.from("/system/bin/sh\0", "utf8");
    let offset = 0;
    while (true) {
      const idx = buf.indexOf(needle, offset);
      if (idx === -1) break;
      repl.copy(buf, idx);
      buf.fill(0, idx + repl.length, idx + needle.length);
      offset = idx + needle.length;
    }
  }

  fs.writeFileSync(filePath, buf);
}

function readElfDynamic(filePath) {
  const buf = fs.readFileSync(filePath);
  const e_shoff = Number(buf.readBigUInt64LE(40));
  const e_shentsize = buf.readUInt16LE(58);
  const e_shnum = buf.readUInt16LE(60);
  const sections = [];
  for (let i = 0; i < e_shnum; i += 1) {
    const off = e_shoff + i * e_shentsize;
    sections.push({
      sh_type: buf.readUInt32LE(off + 4),
      sh_offset: Number(buf.readBigUInt64LE(off + 24)),
      sh_size: Number(buf.readBigUInt64LE(off + 32)),
      sh_link: buf.readUInt32LE(off + 40),
    });
  }
  const needed = [];
  const runpath = [];
  const soname = [];
  for (const sec of sections) {
    if (sec.sh_type !== 6) continue;
    const dynstrOff = sections[sec.sh_link].sh_offset;
    for (let pos = sec.sh_offset; pos < sec.sh_offset + sec.sh_size; pos += 16) {
      const d_tag = Number(buf.readBigInt64LE(pos));
      const d_val = Number(buf.readBigUInt64LE(pos + 8));
      if (d_tag === 0) break;
      if (d_tag === 1 || d_tag === 14 || d_tag === 15 || d_tag === 29) {
        let end = dynstrOff + d_val;
        while (end < buf.length && buf[end] !== 0) end += 1;
        const s = buf.subarray(dynstrOff + d_val, end).toString("utf8");
        if (d_tag === 1) needed.push(s);
        else if (d_tag === 14) soname.push(s);
        else runpath.push(s);
      }
    }
  }
  return { needed, soname, runpath };
}

function compileNodeTrampoline(clang, outPath, scriptRelPath) {
  const srcPath = path.join(CACHE_DIR, `${path.basename(outPath)}.c`);
  const code = `
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  const char *lib_dir = getenv("RINGLY_LIB_DIR");
  const char *daemon_dir = getenv("RINGLY_DAEMON_DIR");
  if (!lib_dir || !daemon_dir) {
    fprintf(stderr, "Ringly trampoline error: RINGLY_LIB_DIR or RINGLY_DAEMON_DIR unset\\n");
    return 127;
  }
  char node_bin[1024];
  char script_path[1024];
  snprintf(node_bin, sizeof(node_bin), "%s/libnode_bin.so", lib_dir);
  snprintf(script_path, sizeof(script_path), "%s/${scriptRelPath}", daemon_dir);

  char **new_argv = (char **)calloc((size_t)argc + 3, sizeof(char *));
  if (!new_argv) return 126;
  new_argv[0] = node_bin;
  new_argv[1] = script_path;
  for (int i = 1; i < argc; i++) {
    new_argv[i + 1] = argv[i];
  }
  new_argv[argc + 1] = NULL;
  execv(node_bin, new_argv);
  perror("execv libnode_bin.so failed");
  return 127;
}
`;
  fs.writeFileSync(srcPath, code, "utf8");
  run(clang, ["-O2", "-fPIE", "-pie", "-s", srcPath, "-o", outPath]);
}

function compileOpenCodeTrampoline(clang, outPath, opencodeVersion) {
  const srcPath = path.join(CACHE_DIR, `${path.basename(outPath)}.c`);
  const code = `
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
  const char *lib_dir = getenv("RINGLY_LIB_DIR");
  const char *daemon_dir = getenv("RINGLY_DAEMON_DIR");
  if (!lib_dir || !daemon_dir) {
    fprintf(stderr, "Ringly opencode error: RINGLY_LIB_DIR or RINGLY_DAEMON_DIR unset\\n");
    return 127;
  }
  setenv("OPENCODE_DISABLE_AUTOUPDATE", "1", 0);
  if (!getenv("OPENCODE_PTY_SOCKET_DIR")) {
    const char *tmp = getenv("TMPDIR");
    if (tmp && tmp[0]) setenv("OPENCODE_PTY_SOCKET_DIR", tmp, 1);
  }
  char bun_bin[1024];
  char config_arg[1024];
  char entry_path[1024];
  snprintf(bun_bin, sizeof(bun_bin), "%s/libbun_bin.so", lib_dir);
  snprintf(config_arg, sizeof(config_arg), "--config=%s/providers/opencode/bunfig.toml", daemon_dir);
  snprintf(entry_path, sizeof(entry_path), "%s/providers/opencode/index.js", daemon_dir);

  const int fixed = 8;
  char **new_argv = (char **)calloc((size_t)argc + fixed + 1, sizeof(char *));
  if (!new_argv) return 126;
  new_argv[0] = bun_bin;
  new_argv[1] = "--smol";
  new_argv[2] = "--no-install";
  new_argv[3] = "--no-env-file";
  new_argv[4] = "--no-warnings";
  new_argv[5] = config_arg;
  new_argv[6] = "--user-agent=opencode/latest/${opencodeVersion}/cli";
  new_argv[7] = entry_path;
  for (int i = 1; i < argc; i++) {
    new_argv[i + fixed - 1] = argv[i];
  }
  new_argv[argc + fixed - 1] = NULL;
  execv(bun_bin, new_argv);
  perror("execv libbun_bin.so failed");
  return 127;
}
`;
  fs.writeFileSync(srcPath, code, "utf8");
  run(clang, ["-O2", "-fPIE", "-pie", "-s", srcPath, "-o", outPath]);
}

function patchPaseoHostNameJs(stageDir) {
  const hostNamePath = path.join(stageDir, "node_modules/@getpaseo/server/dist/server/server/host-name.js");
  if (!fs.existsSync(hostNamePath)) {
    throw new Error(`host-name.js not found at ${hostNamePath}`);
  }
  // Reads `$PASEO_HOME/host-name.txt` (updated by Ringly when user renames phone host),
  // then `PASEO_HOST_NAME`, then OS hostname mapping Android's "localhost" -> "Local".
  const patched = `import { execFileSync } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { hostname } from "node:os";
import { join } from "node:path";

export function getHostName() {
    const home = process.env.PASEO_HOME;
    if (home) {
        try {
            const p = join(home, "host-name.txt");
            if (existsSync(p)) {
                const custom = readFileSync(p, "utf8").trim();
                if (custom) return custom;
            }
        } catch {}
    }
    const envName = process.env.PASEO_HOST_NAME?.trim();
    if (envName) return envName;
    if (process.platform === "darwin") {
        return execFileSync("/usr/sbin/scutil", ["--get", "ComputerName"], { encoding: "utf8" }).trim();
    }
    const raw = hostname().trim();
    return (!raw || raw.toLowerCase() === "localhost") ? "Local" : raw;
}
`;
  fs.writeFileSync(hostNamePath, patched, "utf8");
}

function fetchAgyAndroidArm64(outSoPath) {
  const agyCache = path.join(CACHE_DIR, "agy-android-arm64");
  fs.mkdirSync(agyCache, { recursive: true });
  const manifestPath = path.join(agyCache, "manifest.json");
  fetchFile(AGY_MANIFEST_URL, manifestPath);
  const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
  const version = manifest.version || "latest";
  const tgzUrl = manifest.url;
  const expectedSha512 = manifest.sha512;
  if (!tgzUrl) throw new Error("Antigravity android_arm64 manifest missing url");

  const tgzPath = path.join(agyCache, `agy-${version}.tar.gz`);
  fetchFile(tgzUrl, tgzPath);

  if (expectedSha512) {
    const actualSha512 = crypto.createHash("sha512").update(fs.readFileSync(tgzPath)).digest("hex");
    if (actualSha512 !== expectedSha512) {
      fs.rmSync(tgzPath, { force: true });
      throw new Error(`Antigravity SHA-512 mismatch: expected ${expectedSha512}, got ${actualSha512}`);
    }
  }

  const extractDir = path.join(agyCache, `extract-${version}`);
  const findAgyBin = () =>
    ["antigravity", "bin/agy", "agy"].map((rel) => path.join(extractDir, rel)).find((p) => fs.existsSync(p));
  if (!findAgyBin()) {
    fs.rmSync(extractDir, { recursive: true, force: true });
    fs.mkdirSync(extractDir, { recursive: true });
    run("tar", ["-xzf", tgzPath, "-C", extractDir]);
  }
  const agyBin = findAgyBin();
  if (!agyBin) throw new Error(`antigravity/agy binary missing inside ${tgzPath}`);
  fs.copyFileSync(agyBin, outSoPath);
  fs.chmodSync(outSoPath, 0o755);
  console.log(`Bundled Google Antigravity CLI (agy ${version}) -> libagy_bin.so`);
}

function stageOpenCode(usrDir, stageDir) {
  const srcDir = path.join(usrDir, "lib/opencode");
  const dstDir = path.join(stageDir, "providers/opencode");
  fs.mkdirSync(dstDir, { recursive: true });

  const nativeLinks = {};
  const entries = fs.readdirSync(srcDir);

  for (const name of entries) {
    const srcPath = path.join(srcDir, name);
    const st = fs.lstatSync(srcPath);
    if (!st.isFile()) continue;

    // Strip non-Android desktop native artifacts & unused standalone web SPA archive
    if (name.endsWith(".dll") || name.endsWith(".dylib") || name.startsWith("bun-app-archive-")) {
      continue;
    }

    if (name.endsWith(".so") || name.endsWith(".node") || name.startsWith("opencode-pty-")) {
      if (!isElf64Aarch64(srcPath)) continue;
      const { needed } = readElfDynamic(srcPath);
      if (needed.some((d) => d.includes(".so.6") || d.includes("libpthread"))) continue;

      let libName;
      let patchShell = false;
      if (name.startsWith("libopentui-")) {
        libName = "libopencode_opentui.so";
      } else if (name === "watcher.node") {
        libName = "libopencode_watcher.so";
      } else if (name.startsWith("opencode-pty-")) {
        libName = "libopencode_pty.so";
        patchShell = true;
      } else {
        continue;
      }

      const jniOut = path.join(JNI_DIR, libName);
      fs.copyFileSync(srcPath, jniOut);
      patchElfInPlace(jniOut, { patchShell });
      fs.chmodSync(jniOut, 0o755);
      nativeLinks[name] = libName;
      continue;
    }

    const dstPath = path.join(dstDir, name);
    if (name.endsWith(".js")) {
      let text = fs.readFileSync(srcPath, "utf8");
      // Rewrite hardcoded Termux chunk imports to relative ESM imports
      text = text.replaceAll('"/data/data/com.termux/files/usr/lib/opencode/chunk-', '"./chunk-');
      // Rewrite hardcoded Termux asset/binary string literals to relocatable URLs
      text = text.replace(
        /"\/data\/data\/com\.termux\/files\/usr\/lib\/opencode\/([^"]+)"/g,
        '(new URL("./$1",import.meta.url).pathname)',
      );
      text = text.replace("#!/data/data/com.termux/files/usr/bin/env bun", "#!/usr/bin/env bun");
      fs.writeFileSync(dstPath, text, "utf8");
    } else {
      fs.copyFileSync(srcPath, dstPath);
    }
  }

  fs.writeFileSync(path.join(dstDir, ".native-links.json"), JSON.stringify(nativeLinks, null, 2) + "\n", "utf8");
  console.log(`Staged OpenCode provider with native links:`, nativeLinks);
  return Object.values(nativeLinks).map((l) => path.join(JNI_DIR, l));
}

function stageClaudeCode(stageDir) {
  const claudeCache = path.join(CACHE_DIR, `claude-${CLAUDE_CODE_VERSION}`);
  const pkgDir = path.join(claudeCache, "package");
  if (!fs.existsSync(path.join(pkgDir, "cli.js"))) {
    fs.rmSync(claudeCache, { recursive: true, force: true });
    fs.mkdirSync(claudeCache, { recursive: true });
    run("npm", ["pack", `@anthropic-ai/claude-code@${CLAUDE_CODE_VERSION}`, "--silent"], { cwd: claudeCache });
    const tgz = fs.readdirSync(claudeCache).find((f) => f.endsWith(".tgz"));
    run("tar", ["-xzf", tgz], { cwd: claudeCache });
  }
  const dstDir = path.join(stageDir, "providers/claude");
  fs.mkdirSync(dstDir, { recursive: true });
  for (const entry of fs.readdirSync(pkgDir)) {
    if (entry === "vendor") continue; // Drop desktop ripgrep binaries; native Android `rg` is on PATH.
    run("cp", ["-a", path.join(pkgDir, entry), path.join(dstDir, entry)]);
  }
  console.log(`Staged Claude Code CLI (${CLAUDE_CODE_VERSION})`);
}

function stagePiAgent(stageDir) {
  const piCache = path.join(CACHE_DIR, `pi-${PI_AGENT_VERSION}`);
  const piCli = path.join(piCache, "node_modules/@mariozechner/pi-coding-agent/dist/cli.js");
  if (!fs.existsSync(piCli)) {
    fs.rmSync(piCache, { recursive: true, force: true });
    fs.mkdirSync(piCache, { recursive: true });
    fs.writeFileSync(
      path.join(piCache, "package.json"),
      JSON.stringify(
        {
          name: "ringly-embedded-pi",
          private: true,
          dependencies: {
            "@mariozechner/pi-coding-agent": PI_AGENT_VERSION,
          },
        },
        null,
        2,
      ),
    );
    run(
      "npm",
      ["install", "--omit=dev", "--omit=optional", "--ignore-scripts", "--no-audit", "--no-fund"],
      { cwd: piCache },
    );
  }
  const dstDir = path.join(stageDir, "providers/pi");
  fs.mkdirSync(dstDir, { recursive: true });
  run("cp", ["-a", path.join(piCache, "node_modules"), path.join(dstDir, "node_modules")]);
  // Prune non-runtime docs/types/maps/examples/desktop native files
  run("python3", [
    "-c",
    `
import os, shutil, sys
root = sys.argv[1]
for dirpath, dirnames, filenames in os.walk(root):
    for d in list(dirnames):
        if d in ("examples", "docs", "test", "tests", "__tests__"):
            shutil.rmtree(os.path.join(dirpath, d), ignore_errors=True)
            dirnames.remove(d)
    for fn in filenames:
        p = os.path.join(dirpath, fn)
        if fn.endswith((".d.ts", ".d.cts", ".d.mts", ".map", ".md", ".ts", ".tsx")) and not fn.endswith(".d.js"):
            if os.path.basename(dirpath) != "themes":
                try: os.remove(p)
                except OSError: pass
`,
    path.join(dstDir, "node_modules"),
  ]);
  console.log(`Staged Pi Coding Agent (${PI_AGENT_VERSION})`);
}

function stageGemCli(stageDir) {
  const localGemDir = path.join(os.homedir(), ".local/share/gem");
  let gemSrc = localGemDir;
  if (!fs.existsSync(path.join(gemSrc, "bin/gem.mjs"))) {
    gemSrc = path.join(CACHE_DIR, "gem-repo");
    if (!fs.existsSync(path.join(gemSrc, "bin/gem.mjs"))) {
      fs.rmSync(gemSrc, { recursive: true, force: true });
      run("git", ["clone", "--depth", "1", "https://github.com/iolmoapp/gem.git", gemSrc]);
    }
  }
  const dstDir = path.join(stageDir, "providers/gem");
  fs.mkdirSync(dstDir, { recursive: true });
  for (const item of ["package.json", "LICENSE", "bin", "src"]) {
    const s = path.join(gemSrc, item);
    if (fs.existsSync(s)) run("cp", ["-a", s, path.join(dstDir, item)]);
  }
  console.log(`Staged Gem CLI from ${gemSrc}`);
}

function stageAntigravitlyPlugin(stageDir) {
  const localPluginDir = path.resolve(REPO_ROOT, "../antigravitly");
  let srcDir = localPluginDir;
  if (!fs.existsSync(path.join(srcDir, "paseo-plugin.json"))) {
    srcDir = path.join(CACHE_DIR, "antigravitly-repo");
    if (!fs.existsSync(path.join(srcDir, "paseo-plugin.json"))) {
      fs.rmSync(srcDir, { recursive: true, force: true });
      run("git", ["clone", "--depth", "1", "https://github.com/iolmoapp/antigravitly.git", srcDir]);
    }
  }
  const dstDir = path.join(stageDir, "plugins/antigravitly");
  fs.mkdirSync(dstDir, { recursive: true });
  for (const item of [
    "paseo-plugin.json",
    "package.json",
    "tsconfig.json",
    "OVERVIEW.md",
    "LICENSE",
    "index.client.tsx",
    "index.server.ts",
    "assets",
    "client",
    "server",
    "shared",
  ]) {
    const s = path.join(srcDir, item);
    if (fs.existsSync(s)) run("cp", ["-a", s, path.join(dstDir, item)]);
  }
  console.log(`Staged Antigravitly Paseo plugin from ${srcDir}`);
}

function main() {
  fs.mkdirSync(CACHE_DIR, { recursive: true });
  const clang = findNdkBin("aarch64-linux-android26-clang");
  console.log("Using NDK clang:", clang);

  // 1. Download Termux Packages index + required ARM64 .deb files
  const indexFile = path.join(CACHE_DIR, "Packages");
  fetchFile(`${TERMUX_BASE}/dists/stable/main/binary-aarch64/Packages`, indexFile);
  const indexText = fs.readFileSync(indexFile, "utf8");
  const pkgIndex = new Map();
  for (const block of indexText.trim().split("\n\n")) {
    const rec = {};
    for (const line of block.split("\n")) {
      const idx = line.indexOf(": ");
      if (idx > 0) rec[line.slice(0, idx)] = line.slice(idx + 2);
    }
    if (rec.Package) pkgIndex.set(rec.Package, rec);
  }

  const debDir = path.join(CACHE_DIR, "debs");
  const rootfsDir = path.join(CACHE_DIR, "rootfs");
  fs.mkdirSync(debDir, { recursive: true });
  fs.rmSync(rootfsDir, { recursive: true, force: true });
  fs.mkdirSync(rootfsDir, { recursive: true });

  const opencodeVersion = (pkgIndex.get("opencode")?.Version || "2.6.7").split("-")[0];

  for (const pkg of TERMUX_PKGS) {
    const rec = pkgIndex.get(pkg);
    if (!rec?.Filename) throw new Error(`Termux package not found in index: ${pkg}`);
    const debPath = path.join(debDir, `${pkg}_${rec.Version}.deb`);
    fetchFile(`${TERMUX_BASE}/${rec.Filename}`, debPath);
  }

  // Extract all .debs with Python (handles GNU ar member trailing slashes + tar.xz cleanly on macOS)
  run("python3", [
    "-c",
    `
import os, io, glob, tarfile, lzma, sys
deb_dir, out_dir = sys.argv[1], sys.argv[2]
for deb in sorted(glob.glob(os.path.join(deb_dir, "*.deb"))):
    with open(deb, "rb") as f:
        assert f.read(8) == b"!<arch>\\n"
        while True:
            hdr = f.read(60)
            if len(hdr) < 60: break
            name = hdr[:16].decode("ascii").strip().rstrip("/")
            size = int(hdr[48:58].decode("ascii").strip())
            body = f.read(size)
            if size % 2 == 1: f.read(1)
            if name.startswith("data.tar"):
                raw = lzma.decompress(body) if name.endswith(".xz") else body
                with tarfile.open(fileobj=io.BytesIO(raw)) as tf:
                    tf.extractall(out_dir)
                break
`,
    debDir,
    rootfsDir,
  ]);

  // 2. Populate jniLibs/arm64-v8a/ with patched Node 24, Git, Bun, Codex, Ripgrep, Agy, esbuild, shared libs, and trampolines
  const usr = path.join(rootfsDir, "data/data/com.termux/files/usr");
  const libDir = path.join(usr, "lib");

  fs.rmSync(JNI_DIR, { recursive: true, force: true });
  fs.mkdirSync(JNI_DIR, { recursive: true });

  const stageDir = path.join(CACHE_DIR, "runtime-stage");
  fs.rmSync(stageDir, { recursive: true, force: true });
  fs.mkdirSync(stageDir, { recursive: true });

  const binsToInstall = [
    { src: path.join(usr, "bin/node"), dst: "libnode_bin.so", patchShell: true },
    { src: path.join(usr, "bin/git"), dst: "libgit_bin.so", patchShell: true },
    { src: path.join(usr, "libexec/git-core/git-remote-https"), dst: "libgit_remote_https.so", patchShell: false },
    { src: path.join(usr, "bin/bun"), dst: "libbun_bin.so", patchShell: true },
    { src: path.join(usr, "bin/codex"), dst: "libcodex_bin.so", patchShell: true },
    { src: path.join(usr, "bin/rg"), dst: "librg_bin.so", patchShell: false },
  ];
  for (const item of binsToInstall) {
    const outPath = path.join(JNI_DIR, item.dst);
    fs.copyFileSync(fs.realpathSync(item.src), outPath);
    patchElfInPlace(outPath, { patchShell: item.patchShell });
    fs.chmodSync(outPath, 0o755);
  }

  // Stage OpenCode + extract its Android ARM64 native .so/.node/pty files into jniLibs
  const opencodeJniLibs = stageOpenCode(usr, stageDir);

  // Fetch official Google Android ARM64 `agy` binary
  const agyOut = path.join(JNI_DIR, "libagy_bin.so");
  fetchAgyAndroidArm64(agyOut);

  // BFS transitive shared libs across all native binaries
  const queue = [
    ...binsToInstall.map((b) => path.join(JNI_DIR, b.dst)),
    ...opencodeJniLibs,
    agyOut,
  ];
  const copiedLibs = new Set();
  const reverseSoname = Object.fromEntries(Object.entries(SONAME_MAP).map(([orig, mapped]) => [mapped, orig]));

  while (queue.length > 0) {
    const cur = queue.shift();
    const { needed } = readElfDynamic(cur);
    for (const dep of needed) {
      if (ANDROID_SYS_LIBS.has(dep) || copiedLibs.has(dep)) continue;
      const origName = reverseSoname[dep] || dep;
      const srcPath = path.join(libDir, origName);
      if (!fs.existsSync(srcPath)) {
        throw new Error(`Missing shared library ${origName} (needed as ${dep} by ${path.basename(cur)})`);
      }
      const dstPath = path.join(JNI_DIR, dep);
      fs.copyFileSync(fs.realpathSync(srcPath), dstPath);
      patchElfInPlace(dstPath, { patchShell: false });
      fs.chmodSync(dstPath, 0o755);
      copiedLibs.add(dep);
      queue.push(dstPath);
    }
  }

  // Add official @esbuild/android-arm64 native binary
  const esbuildCache = path.join(CACHE_DIR, `esbuild-${ESBUILD_VERSION}`);
  const esbuildBin = path.join(esbuildCache, "package/bin/esbuild");
  if (!fs.existsSync(esbuildBin)) {
    fs.mkdirSync(esbuildCache, { recursive: true });
    run("npm", ["pack", `@esbuild/android-arm64@${ESBUILD_VERSION}`, "--silent"], { cwd: esbuildCache });
    run("tar", ["-xzf", `esbuild-android-arm64-${ESBUILD_VERSION}.tgz`], { cwd: esbuildCache });
  }
  fs.copyFileSync(esbuildBin, path.join(JNI_DIR, "libesbuild.so"));
  fs.chmodSync(path.join(JNI_DIR, "libesbuild.so"), 0o755);

  // Compile tiny NDK C trampolines so PATH symlinks execute cleanly under targetSdk 35 W^X
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libnpm_bin.so"), "npm/bin/npm-cli.js");
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libnpx_bin.so"), "npm/bin/npx-cli.js");
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libpaseo_bin.so"), "node_modules/@getpaseo/cli/bin/paseo");
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libclaude_bin.so"), "providers/claude/cli.js");
  compileNodeTrampoline(
    clang,
    path.join(JNI_DIR, "libpi_bin.so"),
    "providers/pi/node_modules/@mariozechner/pi-coding-agent/dist/cli.js",
  );
  compileNodeTrampoline(clang, path.join(JNI_DIR, "libgem_bin.so"), "providers/gem/bin/gem.mjs");
  compileOpenCodeTrampoline(clang, path.join(JNI_DIR, "libopencode_bin.so"), opencodeVersion);

  // 3. Strictly audit EVERY ELF in jniLibs/arm64-v8a/
  const jniFiles = new Set(fs.readdirSync(JNI_DIR));
  for (const file of Array.from(jniFiles).sort()) {
    if (!file.startsWith("lib") || !file.endsWith(".so")) {
      throw new Error(`Invalid jniLibs filename: ${file}`);
    }
    const { needed, runpath } = readElfDynamic(path.join(JNI_DIR, file));
    for (const dep of needed) {
      if (ANDROID_SYS_LIBS.has(dep)) continue;
      if (!dep.endsWith(".so") || !jniFiles.has(dep)) {
        throw new Error(`Broken DT_NEEDED in ${file}: ${dep}`);
      }
    }
    for (const rp of runpath) {
      if (rp.includes("com.termux")) {
        throw new Error(`Unpatched Termux RUNPATH in ${file}: ${rp}`);
      }
    }
  }
  console.log(`ELF audit PASSED for all ${jniFiles.size} arm64-v8a libraries!`);

  // 4. Stage pruned @getpaseo/server + @getpaseo/cli + npm + cert.pem + providers + plugins into runtime.tgz
  const nmCache = path.join(CACHE_DIR, `paseo-nm-${PASEO_VERSION}`);
  if (!fs.existsSync(path.join(nmCache, "node_modules/@getpaseo/server/package.json"))) {
    fs.mkdirSync(nmCache, { recursive: true });
    fs.writeFileSync(
      path.join(nmCache, "package.json"),
      JSON.stringify(
        {
          name: "ringly-embedded-paseo",
          private: true,
          dependencies: {
            "@getpaseo/server": PASEO_VERSION,
            "@getpaseo/cli": PASEO_VERSION,
          },
        },
        null,
        2,
      ),
    );
    run(
      "npm",
      ["install", "--omit=dev", "--omit=optional", "--ignore-scripts", "--no-audit", "--no-fund"],
      { cwd: nmCache },
    );
  }

  const dstNm = path.join(stageDir, "node_modules");
  run("cp", ["-a", path.join(nmCache, "node_modules"), dstNm]);
  for (const drop of ["node-pty", "sherpa-onnx-node"]) {
    fs.rmSync(path.join(dstNm, drop), { recursive: true, force: true });
  }
  // Prune large unused TypeScript server/locale files while keeping typescript/lib/typescript.js (required by Paseo's plugin compiler).
  const tsLibDir = path.join(dstNm, "typescript/lib");
  if (fs.existsSync(tsLibDir)) {
    for (const entry of fs.readdirSync(tsLibDir)) {
      if (entry === "typescript.js") continue;
      fs.rmSync(path.join(tsLibDir, entry), { recursive: true, force: true });
    }
  }
  fs.rmSync(path.join(dstNm, "typescript/bin"), { recursive: true, force: true });
  // Remove .d.ts, .map, .md, and standalone .ts OUTSIDE builtin-plugins/
  run("python3", [
    "-c",
    `
import os, sys
root = sys.argv[1]
for dirpath, dirnames, filenames in os.walk(root):
    is_builtin = "builtin-plugins" in dirpath
    for fn in filenames:
        p = os.path.join(dirpath, fn)
        if fn.endswith((".d.ts", ".d.cts", ".d.mts", ".map")):
            os.remove(p)
        elif fn.endswith(".md") and fn.lower() not in ("overview.md",):
            os.remove(p)
        elif not is_builtin and fn.endswith((".ts", ".tsx")) and not fn.endswith(".d.ts"):
            os.remove(p)
`,
    dstNm,
  ]);

  // Patch @getpaseo/server host-name.js so embedded daemon defaults to "Local" and respects Ringly renames
  patchPaseoHostNameJs(stageDir);

  // Stage pure-JS agent providers (Claude Code, Pi, Gem CLI)
  stageClaudeCode(stageDir);
  stagePiAgent(stageDir);
  stageGemCli(stageDir);

  // Bundle pure-JS npm CLI so Paseo plugin installs work directly on phone
  const npmCache = path.join(CACHE_DIR, "npm-cli");
  if (!fs.existsSync(path.join(npmCache, "package/bin/npm-cli.js"))) {
    fs.mkdirSync(npmCache, { recursive: true });
    run("npm", ["pack", "npm@11", "--silent"], { cwd: npmCache });
    const tgz = fs.readdirSync(npmCache).find((f) => f.startsWith("npm-") && f.endsWith(".tgz"));
    run("tar", ["-xzf", tgz], { cwd: npmCache });
  }
  run("cp", ["-a", path.join(npmCache, "package"), path.join(stageDir, "npm")]);
  fs.rmSync(path.join(stageDir, "npm/docs"), { recursive: true, force: true });
  fs.rmSync(path.join(stageDir, "npm/man"), { recursive: true, force: true });

  // Copy CA cert bundle + empty git-templates
  const certSrc = path.join(usr, "etc/tls/cert.pem");
  fs.copyFileSync(certSrc, path.join(stageDir, "cert.pem"));
  fs.mkdirSync(path.join(stageDir, "git-templates"), { recursive: true });

  // Bundle Ringly Paseo plugin + Antigravitly Paseo plugin pre-installed!
  const pluginSrc = path.join(REPO_ROOT, "plugin");
  const pluginDst = path.join(stageDir, "plugins/ringly");
  fs.mkdirSync(pluginDst, { recursive: true });
  for (const item of [
    "paseo-plugin.json",
    "package.json",
    "package-lock.json",
    "tsconfig.json",
    "OVERVIEW.md",
    "index.client.tsx",
    "index.server.ts",
    "assets",
    "client",
    "server",
    "shared",
  ]) {
    const s = path.join(pluginSrc, item);
    if (fs.existsSync(s)) {
      run("cp", ["-a", s, path.join(pluginDst, item)]);
    }
  }
  run("npm", ["ci", "--omit=dev", "--ignore-scripts", "--no-audit", "--no-fund"], { cwd: pluginDst });
  stageAntigravitlyPlugin(stageDir);

  // Pack compressed runtime archive into Android assets (.tgz so AAPT2 never strips .gz!)
  fs.rmSync(ASSETS_DAEMON_DIR, { recursive: true, force: true });
  fs.mkdirSync(ASSETS_DAEMON_DIR, { recursive: true });
  const archivePath = path.join(ASSETS_DAEMON_DIR, "runtime.tgz");
  run("tar", ["-czf", archivePath, "-C", stageDir, "."], {
    env: { ...process.env, COPYFILE_DISABLE: "1" },
  });

  const hash = crypto
    .createHash("sha256")
    .update(fs.readFileSync(archivePath))
    .digest("hex")
    .slice(0, 16);
  fs.writeFileSync(path.join(ASSETS_DAEMON_DIR, "runtime-version.txt"), `${PASEO_VERSION}-${hash}\n`, "utf8");

  const szMb = (fs.statSync(archivePath).size / 1e6).toFixed(1);
  console.log(`Built ${archivePath} (${szMb} MB), version=${PASEO_VERSION}-${hash}`);
}

main();
