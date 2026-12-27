#!/usr/bin/env node
/**
 * Builds the embedded Android ARM64 Paseo daemon runtime for Ringly APK:
 *   1. Fetches Termux ARM64 `nodejs-lts` (Node 24 LTS) + `git` + transitive shared libs + `ca-certificates`
 *   2. Performs exact same-length ELF `.dynstr` patching (`libfoo.so.X` -> `libfoo_X.so`, RUNPATH -> `$ORIGIN`,
 *      and `/data/data/com.termux/files/usr/bin/sh` -> `/system/bin/sh`) so all binaries run cleanly from
 *      Android's `nativeLibraryDir` under `targetSdk 35` W^X (`extractNativeLibs=true`).
 *   3. Bundles `@esbuild/android-arm64@0.25.12` as `libesbuild.so` and compiles tiny NDK C trampolines
 *      (`libnpm_bin.so`, `libnpx_bin.so`, `libpaseo_bin.so`) into `jniLibs/arm64-v8a/`.
 *   4. Verifies every ELF in `jniLibs/arm64-v8a/` has a 100% closed dependency graph with zero versioned `.so.X` refs.
 *   5. Packs pruned `@getpaseo/server@0.22.4` + `@getpaseo/cli@0.22.4` + `npm` + `cert.pem` + local `ringly` plugin
 *      into `android/app/src/main/assets/paseo-daemon/runtime.tar.gz`.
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

function compileTrampoline(clang, outPath, scriptRelPath) {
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

  // 2. Populate jniLibs/arm64-v8a/ with patched Node 24, Git, Git HTTPS helper, esbuild, shared libs, and trampolines
  const usr = path.join(rootfsDir, "data/data/com.termux/files/usr");
  const libDir = path.join(usr, "lib");

  fs.rmSync(JNI_DIR, { recursive: true, force: true });
  fs.mkdirSync(JNI_DIR, { recursive: true });

  // Copy primary executables
  const binsToInstall = [
    { src: path.join(usr, "bin/node"), dst: "libnode_bin.so", patchShell: true },
    { src: path.join(usr, "bin/git"), dst: "libgit_bin.so", patchShell: true },
    { src: path.join(usr, "libexec/git-core/git-remote-https"), dst: "libgit_remote_https.so", patchShell: false },
  ];
  for (const item of binsToInstall) {
    const outPath = path.join(JNI_DIR, item.dst);
    fs.copyFileSync(fs.realpathSync(item.src), outPath);
    patchElfInPlace(outPath, { patchShell: item.patchShell });
    fs.chmodSync(outPath, 0o755);
  }

  // BFS transitive shared libs from node + git + git-remote-https
  const queue = binsToInstall.map((b) => path.join(JNI_DIR, b.dst));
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

  // Compile tiny NDK C trampolines so PATH symlinks (`npm`, `npx`, `paseo`) execute cleanly under targetSdk 35 W^X
  compileTrampoline(clang, path.join(JNI_DIR, "libnpm_bin.so"), "npm/bin/npm-cli.js");
  compileTrampoline(clang, path.join(JNI_DIR, "libnpx_bin.so"), "npm/bin/npx-cli.js");
  compileTrampoline(clang, path.join(JNI_DIR, "libpaseo_bin.so"), "node_modules/@getpaseo/cli/bin/paseo");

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

  // 4. Stage pruned @getpaseo/server + @getpaseo/cli + npm + cert.pem + ringly plugin into runtime.tar.gz
  const stageDir = path.join(CACHE_DIR, "runtime-stage");
  fs.rmSync(stageDir, { recursive: true, force: true });
  fs.mkdirSync(stageDir, { recursive: true });

  // Install @getpaseo/server + @getpaseo/cli cleanly in cache dir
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

  // Copy node_modules and prune desktop-only / non-runtime bloat while KEEPING builtin-plugins/*.ts and typescript runtime!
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

  // Bundle pure-JS npm CLI so Paseo plugin installs (`npm ci` / `npm install`) work directly on phone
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

  // Bundle Ringly v2.0.0 Paseo plugin pre-installed with its production node_modules!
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
