#!/usr/bin/env node
// Zero-dependency cache-key calculator for shadow-cljs `:app` release output.
// Runs on plain Node (including ubuntu-slim without bun install) and walks
// CLJS and JVM-macro Clojure inputs from shadow-cljs.edn and data_readers.clj.

import { createHash } from "node:crypto";
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { dirname, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const CACHE_SCHEMA_VERSION = "v1";
const CLJS_RELEASE_PATH = "target/cljs_release";

export function normalizeOs(raw) {
  if (!raw) {
    return process.platform === "darwin" ? "macOS" : "Linux";
  }
  return raw === "Darwin" ? "macOS" : raw;
}

function tokenize(src) {
  const tokens = [];
  let i = 0;
  const n = src.length;
  while (i < n) {
    const ch = src[i];
    if (ch === " " || ch === "\t" || ch === "\n" || ch === "\r" || ch === ",") {
      i++;
      continue;
    }
    if (ch === ";") {
      while (i < n && src[i] !== "\n") i++;
      continue;
    }
    if (ch === '"') {
      let j = i + 1;
      while (j < n) {
        if (src[j] === "\\") j += 2;
        else if (src[j] === '"') {
          j++;
          break;
        } else j++;
      }
      tokens.push(src.slice(i, j));
      i = j;
      continue;
    }
    if (ch === "\\") {
      let j = i + 1;
      if (j < n) {
        j++;
        while (j < n && /[A-Za-z0-9]/.test(src[j])) j++;
      }
      tokens.push(src.slice(i, j));
      i = j;
      continue;
    }
    if (ch === "#" && src[i + 1] === '"') {
      let j = i + 2;
      while (j < n) {
        if (src[j] === "\\") j += 2;
        else if (src[j] === '"') {
          j++;
          break;
        } else j++;
      }
      tokens.push(src.slice(i, j));
      i = j;
      continue;
    }
    if (ch === "#" && src[i + 1] === "?" && src[i + 2] === "@") {
      tokens.push("#?@");
      i += 3;
      continue;
    }
    if (
      ch === "#" &&
      (src[i + 1] === "?" ||
        src[i + 1] === "_" ||
        src[i + 1] === "{" ||
        src[i + 1] === "(")
    ) {
      tokens.push(src.slice(i, i + 2));
      i += 2;
      continue;
    }
    if ("()[]{}^'`~@".includes(ch)) {
      if (ch === "~" && src[i + 1] === "@") {
        tokens.push("~@");
        i += 2;
      } else {
        tokens.push(ch);
        i++;
      }
      continue;
    }
    let j = i;
    while (j < n && !/[\s,;()[\]{}"^'`~@]/.test(src[j])) j++;
    tokens.push(src.slice(i, j));
    i = j;
  }
  return tokens;
}

function parseForms(src, maxForms = Infinity) {
  const tokens = tokenize(src);
  let idx = 0;

  function readOne() {
    while (idx < tokens.length) {
      const t = tokens[idx++];
      if (t === "^" || t === "#_") {
        readOne();
        continue;
      }
      if (t === "'" || t === "`" || t === "~" || t === "~@" || t === "@") {
        return readOne();
      }
      if (t === "#?" || t === "#?@") {
        const inner = readOne();
        return [t, ...(Array.isArray(inner) ? inner : inner ? [inner] : [])];
      }
      if (t === "(" || t === "[" || t === "{" || t === "#{" || t === "#(") {
        const close = t === "(" || t === "#(" ? ")" : t === "[" ? "]" : "}";
        const arr = [];
        while (idx < tokens.length && tokens[idx] !== close) {
          const item = readOne();
          if (item !== null) arr.push(item);
        }
        if (idx < tokens.length && tokens[idx] === close) idx++;
        return arr;
      }
      if (t === ")" || t === "]" || t === "}") return null;
      return t;
    }
    return null;
  }

  const forms = [];
  while (idx < tokens.length && forms.length < maxForms) {
    const f = readOne();
    if (f !== null) forms.push(f);
  }
  return forms;
}

function expandForMode(expr, features) {
  if (typeof expr === "string") return [expr];
  if (expr.length >= 1 && (expr[0] === "#?" || expr[0] === "#?@")) {
    const splicing = expr[0] === "#?@";
    for (let i = 1; i + 1 < expr.length; i += 2) {
      const feat = expr[i];
      const val = expr[i + 1];
      if (
        typeof feat === "string" &&
        (features.has(feat) || feat === ":default")
      ) {
        if (splicing && Array.isArray(val)) {
          const out = [];
          for (const el of val) out.push(...expandForMode(el, features));
          return out;
        }
        return expandForMode(val, features);
      }
    }
    return [];
  }
  const out = [];
  for (const el of expr) {
    out.push(...expandForMode(el, features));
  }
  return [out];
}

function collectLibSpecs(specs, prefix, isMacroClause, out) {
  for (const raw of specs) {
    if (typeof raw === "string") {
      if (!raw.startsWith(":") && !raw.startsWith('"')) {
        const full = prefix ? `${prefix}.${raw}` : raw;
        if (isMacroClause) out.macros.add(full);
        else out.runtime.add(full);
      }
      continue;
    }
    if (!Array.isArray(raw) || raw.length === 0) continue;
    const head = raw[0];
    if (
      typeof head !== "string" ||
      head.startsWith(":") ||
      head.startsWith('"')
    ) {
      continue;
    }
    const rest = raw.slice(1);
    const hasKeywordOpt = rest.some(
      (x) => typeof x === "string" && x.startsWith(":"),
    );
    const isPrefixList =
      rest.length > 0 &&
      !hasKeywordOpt &&
      rest.every(
        (x) =>
          Array.isArray(x) || (typeof x === "string" && !x.startsWith(":")),
      );
    if (isPrefixList) {
      collectLibSpecs(
        rest,
        prefix ? `${prefix}.${head}` : head,
        isMacroClause,
        out,
      );
    } else {
      const full = prefix ? `${prefix}.${head}` : head;
      if (isMacroClause) {
        out.macros.add(full);
      } else {
        out.runtime.add(full);
        for (let i = 0; i < rest.length; i++) {
          if (
            rest[i] === ":refer-macros" ||
            (rest[i] === ":include-macros" && rest[i + 1] === "true")
          ) {
            out.macros.add(full);
          }
        }
      }
    }
  }
}

export function extractDepsFromSource(src, mode) {
  const out = { runtime: new Set(), macros: new Set() };
  const forms = parseForms(src);
  const features =
    mode === "clj" ? new Set([":clj"]) : new Set([":cljs", ":cljs-release"]);

  for (const rawForm of forms) {
    for (const form of expandForMode(rawForm, features)) {
      if (!Array.isArray(form) || form.length === 0) continue;
      if (form[0] === "ns") {
        for (let i = 2; i < form.length; i++) {
          const clause = form[i];
          if (!Array.isArray(clause) || clause.length < 2) continue;
          const kw = clause[0];
          if (kw === ":require" || kw === ":use") {
            collectLibSpecs(clause.slice(1), null, false, out);
          } else if (kw === ":require-macros" || kw === ":use-macros") {
            collectLibSpecs(clause.slice(1), null, true, out);
          }
        }
      }
    }
  }

  if (mode === "clj") {
    const dynRe =
      /(?:requiring-resolve|classloader\/require)\s+'?\[?([a-z][a-z0-9_.-]+)/g;
    let m;
    while ((m = dynRe.exec(src)) !== null) {
      const sym = m[1];
      if (sym.startsWith("metabase")) out.runtime.add(sym);
    }
  }
  return out;
}

function listFilesRecursive(rootDir, repoRoot) {
  const out = [];
  if (!existsSync(rootDir)) return out;
  for (const entry of readdirSync(rootDir, { withFileTypes: true })) {
    const full = resolve(rootDir, entry.name);
    if (entry.isDirectory()) {
      out.push(...listFilesRecursive(full, repoRoot));
    } else if (entry.isFile()) {
      out.push(relative(repoRoot, full).split("\\").join("/"));
    }
  }
  return out;
}

function findNsFile(repoRoot, ns, exts) {
  const rel = ns.replace(/-/g, "_").replace(/\./g, "/");
  for (const dir of ["src", "dev/shadow"]) {
    for (const ext of exts) {
      const relPath = `${dir}/${rel}${ext}`;
      if (existsSync(resolve(repoRoot, relPath))) return relPath;
    }
  }
  return null;
}

function extractSeeds(repoRoot) {
  const cljsEntries = new Set();
  const cljSeeds = new Set();
  const extraFiles = new Set(["shadow-cljs.edn", "deps.edn"]);

  for (const hookFile of listFilesRecursive(
    resolve(repoRoot, "dev/shadow"),
    repoRoot,
  )) {
    if (!hookFile.endsWith("_test.clj")) extraFiles.add(hookFile);
  }

  const shadowText = readFileSync(resolve(repoRoot, "shadow-cljs.edn"), "utf8");
  const shadowForms = parseForms(shadowText, 1);
  function walkShadow(expr) {
    if (!Array.isArray(expr)) return;
    for (let i = 0; i < expr.length; i++) {
      if (expr[i] === ":entries" && Array.isArray(expr[i + 1])) {
        for (const e of expr[i + 1]) {
          if (typeof e === "string") cljsEntries.add(e);
        }
      } else if (expr[i] === ":build-hooks" && Array.isArray(expr[i + 1])) {
        for (const h of expr[i + 1]) {
          if (
            Array.isArray(h) &&
            typeof h[0] === "string" &&
            h[0].includes("/")
          ) {
            cljSeeds.add(h[0].split("/")[0]);
          }
        }
      } else {
        walkShadow(expr[i]);
      }
    }
  }
  for (const f of shadowForms) walkShadow(f);

  const drPath = resolve(repoRoot, "resources/data_readers.clj");
  if (existsSync(drPath)) {
    extraFiles.add("resources/data_readers.clj");
    const drForms = parseForms(readFileSync(drPath, "utf8"), 1);
    if (Array.isArray(drForms[0])) {
      for (let i = 1; i < drForms[0].length; i += 2) {
        const fnSym = drForms[0][i];
        if (typeof fnSym === "string" && fnSym.includes("/")) {
          cljSeeds.add(fnSym.split("/")[0]);
        }
      }
    }
  }

  if (cljsEntries.size === 0) {
    throw new Error("cljs-cache-key: found no :entries in shadow-cljs.edn");
  }

  return {
    cljsEntries: [...cljsEntries],
    cljSeeds: [...cljSeeds],
    extraFiles: [...extraFiles],
  };
}

export function walkCljsReleaseFiles(repoRoot) {
  const { cljsEntries, cljSeeds, extraFiles } = extractSeeds(repoRoot);
  const visitedCljs = new Set();
  const visitedClj = new Set();
  const files = new Set(extraFiles);

  const cljsQ = [...cljsEntries];
  const cljQ = [...cljSeeds];

  while (cljsQ.length > 0 || cljQ.length > 0) {
    while (cljsQ.length > 0) {
      const ns = cljsQ.pop();
      if (visitedCljs.has(ns)) continue;
      visitedCljs.add(ns);

      const cljsFile = findNsFile(repoRoot, ns, [".cljs", ".cljc"]);
      if (cljsFile) {
        files.add(cljsFile);
        const src = readFileSync(resolve(repoRoot, cljsFile), "utf8");
        const deps = extractDepsFromSource(src, "cljs");
        for (const d of deps.runtime) {
          if (!visitedCljs.has(d)) cljsQ.push(d);
        }
        for (const m of deps.macros) {
          if (!visitedClj.has(m)) cljQ.push(m);
        }
        // Implicit same-name companion .clj or self-defining .cljc macros.
        if (cljsFile.endsWith(".cljs")) {
          const companionClj = findNsFile(repoRoot, ns, [".clj"]);
          if (companionClj && !visitedClj.has(ns)) cljQ.push(ns);
        } else if (cljsFile.endsWith(".cljc") && /\(defmacro\b/.test(src)) {
          if (!visitedClj.has(ns)) cljQ.push(ns);
        }
      }
    }

    while (cljQ.length > 0) {
      const ns = cljQ.pop();
      if (visitedClj.has(ns)) continue;
      visitedClj.add(ns);

      const cljFile = findNsFile(repoRoot, ns, [".clj", ".cljc"]);
      if (cljFile) {
        files.add(cljFile);
        const src = readFileSync(resolve(repoRoot, cljFile), "utf8");
        const deps = extractDepsFromSource(src, "clj");
        for (const d of deps.runtime) {
          if (!visitedClj.has(d)) cljQ.push(d);
        }
        for (const m of deps.macros) {
          if (!visitedClj.has(m)) cljQ.push(m);
        }
      }
    }
  }

  return [...files].sort();
}

function readSingleMatch(text, regex, label) {
  const matches = [...text.matchAll(regex)];
  if (matches.length !== 1) {
    throw new Error(
      `cljs-cache-key: expected exactly 1 ${label}, found ${matches.length}`,
    );
  }
  return matches[0][1];
}

function readToolchainVersions(repoRoot, env = process.env) {
  const lockText = readFileSync(resolve(repoRoot, "bun.lock"), "utf8");
  const shadowCljsVersion = readSingleMatch(
    lockText,
    /"shadow-cljs":\s*\["shadow-cljs@([^"]+)"/g,
    "resolved shadow-cljs version in bun.lock",
  );

  const cacheKeysText = readFileSync(
    resolve(repoRoot, ".github/scripts/cache-keys.sh"),
    "utf8",
  );
  const clojureVersion = readSingleMatch(
    cacheKeysText,
    /^CLOJURE_VERSION="([^"]+)"$/gm,
    "CLOJURE_VERSION in .github/scripts/cache-keys.sh",
  );

  const javaVersion = String(env.JAVA_VERSION || "25");
  return { shadowCljsVersion, clojureVersion, javaVersion };
}

export function computeCljsCacheSpec(repoRoot, env = process.env) {
  const os = normalizeOs(env.RUNNER_OS);
  const files = walkCljsReleaseFiles(repoRoot);
  const toolchain = readToolchainVersions(repoRoot, env);

  const hash = createHash("sha256");
  hash.update(`schema:${CACHE_SCHEMA_VERSION}\0`);
  hash.update(`shadow-cljs:${toolchain.shadowCljsVersion}\0`);
  hash.update(`clojure:${toolchain.clojureVersion}\0`);
  hash.update(`java:${toolchain.javaVersion}\0`);
  for (const relPath of files) {
    const absPath = resolve(repoRoot, relPath);
    if (!existsSync(absPath) || !statSync(absPath).isFile()) {
      throw new Error(`cljs-cache-key: missing file ${relPath}`);
    }
    hash.update(relPath);
    hash.update("\0");
    hash.update(readFileSync(absPath));
    hash.update("\0");
  }

  const digest = hash.digest("hex");
  const prefix = `cljs-release-${os}-${CACHE_SCHEMA_VERSION}-`;
  return {
    path: CLJS_RELEASE_PATH,
    prefix,
    key: `${prefix}${digest}`,
    digest,
    files,
    toolchain,
  };
}

function collectAnaRepoFiles(repoRoot, anaDir) {
  const absRoot = resolve(repoRoot);
  const absAna = resolve(repoRoot, anaDir);
  if (!existsSync(absAna)) {
    throw new Error(
      `cljs-cache-key: analyzer directory does not exist: ${anaDir}`,
    );
  }

  const found = new Set();
  const rootPrefix = `${absRoot.split("\\").join("/")}/`;
  const transitFiles = listFilesRecursive(absAna, absAna).filter((f) =>
    f.endsWith(".cache.transit.json"),
  );
  if (transitFiles.length === 0) {
    throw new Error(
      `cljs-cache-key: no analyzer cache files found in ${anaDir}`,
    );
  }

  for (const relTransit of transitFiles) {
    const relSrc = relTransit.replace(/\.cache\.transit\.json$/, "");
    for (const dir of ["src", "dev/shadow", "resources"]) {
      const candidate = `${dir}/${relSrc}`;
      if (existsSync(resolve(absRoot, candidate))) {
        found.add(candidate);
      }
    }

    const parsed = JSON.parse(
      readFileSync(resolve(absAna, relTransit), "utf8"),
    );
    if (Array.isArray(parsed) && parsed[0] === "^ ") {
      for (let i = 1; i + 1 < parsed.length; i += 2) {
        if (parsed[i] !== "~:clj-info") continue;
        const cljInfo = parsed[i + 1];
        if (Array.isArray(cljInfo) && cljInfo[0] === "^ ") {
          for (let j = 1; j + 1 < cljInfo.length; j += 2) {
            const url = cljInfo[j];
            if (typeof url === "string" && url.startsWith("file:")) {
              const filePath = decodeURIComponent(url.slice("file:".length));
              if (filePath.startsWith(rootPrefix)) {
                const rel = filePath.slice(rootPrefix.length);
                if (existsSync(resolve(absRoot, rel))) {
                  found.add(rel);
                }
              }
            }
          }
        }
      }
    }
  }

  return [...found].sort();
}

export function verifyAnaCoverage(repoRoot, anaDir) {
  const walked = new Set(walkCljsReleaseFiles(repoRoot));
  const actual = collectAnaRepoFiles(repoRoot, anaDir);
  const missing = actual.filter((f) => !walked.has(f));
  return { walkedCount: walked.size, actualCount: actual.length, missing };
}

function main(argv) {
  const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
  let verifyAnaDir = null;
  let listFiles = false;
  let asJson = false;
  let queryKey = null;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === "--verify-ana") {
      verifyAnaDir = argv[++i];
      if (!verifyAnaDir) {
        throw new Error("cljs-cache-key: --verify-ana requires a directory");
      }
    } else if (arg === "--list-files") {
      listFiles = true;
    } else if (arg === "--json") {
      asJson = true;
    } else if (!arg.startsWith("-")) {
      queryKey = arg;
    } else {
      throw new Error(`cljs-cache-key: unknown argument ${arg}`);
    }
  }

  if (verifyAnaDir) {
    const { walkedCount, actualCount, missing } = verifyAnaCoverage(
      repoRoot,
      verifyAnaDir,
    );
    if (missing.length > 0) {
      process.stderr.write(
        `::error::cljs-cache-key: ${missing.length} file(s) compiled by shadow-cljs are missing from the cache key:\n`,
      );
      for (const f of missing) process.stderr.write(`  ${f}\n`);
      process.exit(1);
    }
    process.stdout.write(
      `Verified CLJS cache key covers all ${actualCount} shadow-cljs repo inputs (${walkedCount} walked).\n`,
    );
    return;
  }

  const spec = computeCljsCacheSpec(repoRoot);
  if (listFiles) {
    for (const f of spec.files) process.stdout.write(`${f}\n`);
    return;
  }
  if (asJson) {
    process.stdout.write(`${JSON.stringify(spec, null, 2)}\n`);
    return;
  }

  const outputs = {
    "cljs-release-path": spec.path,
    "cljs-release-key": spec.key,
    "cljs-release-prefix": spec.prefix,
    "cljs-release-digest": spec.digest,
  };

  if (queryKey) {
    if (!(queryKey in outputs)) {
      process.stderr.write(
        `::error::cljs-cache-key: unknown output '${queryKey}'\n`,
      );
      process.exit(1);
    }
    process.stdout.write(`${outputs[queryKey]}\n`);
    return;
  }

  for (const [k, v] of Object.entries(outputs)) {
    process.stdout.write(`${k}=${v}\n`);
  }
}

if (
  process.argv[1] &&
  resolve(process.argv[1]) === fileURLToPath(import.meta.url)
) {
  try {
    main(process.argv.slice(2));
  } catch (err) {
    process.stderr.write(
      `::error::${err instanceof Error ? err.message : String(err)}\n`,
    );
    process.exit(1);
  }
}
