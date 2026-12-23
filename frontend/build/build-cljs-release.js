// @ts-check

const { execFileSync, spawnSync } = require("child_process");
const { createHash } = require("crypto");
const fs = require("fs");
const path = require("path");

const OUTPUT = "target/cljs_release";
const MANIFEST = `${OUTPUT}.manifest.json`;
const SOURCE_EXTENSION = /\.(clj|cljc|cljs|js)$/;
const SHA256 = /^[a-f0-9]{64}$/;

/** @param {string} a @param {string} b */
function comparePaths(a, b) {
  return a < b ? -1 : a > b ? 1 : 0;
}

/** @param {string} directory @param {string} [prefix] @returns {string[]} */
function listFiles(directory, prefix = "") {
  if (!fs.lstatSync(directory).isDirectory()) {
    throw new Error(`Not a directory: ${directory}`);
  }
  return fs.readdirSync(directory, { withFileTypes: true }).flatMap((entry) => {
    const relativePath = `${prefix}${entry.name}`;
    if (entry.isDirectory()) {
      return listFiles(path.join(directory, entry.name), `${relativePath}/`);
    }
    if (!entry.isFile()) {
      throw new Error(
        `Not a regular file: ${path.join(directory, entry.name)}`,
      );
    }
    return [relativePath];
  });
}

/** @param {Buffer} content */
function sha256(content) {
  return createHash("sha256").update(new Uint8Array(content)).digest("hex");
}

/** @param {string} tool @param {string} flag @param {NodeJS.ProcessEnv} env */
function toolVersion(tool, flag, env) {
  const result = spawnSync(tool, [flag], { encoding: "utf8", env });
  if (result.error) {
    throw result.error;
  }
  const version = `${result.stdout}\n${result.stderr}`.trim();
  if (result.status !== 0 || !version) {
    throw new Error(
      `${tool} ${flag} failed or returned no version: ${version}`,
    );
  }
  return version;
}

function computeInputHash() {
  const sources = ["src", "dev/shadow"].flatMap((directory) => {
    const files = listFiles(directory).filter((file) =>
      SOURCE_EXTENSION.test(file),
    );
    if (files.length === 0) {
      throw new Error(`No CLJS release inputs in ${directory}`);
    }
    return files.map((file) => `${directory}/${file}`);
  });
  const patches = fs.existsSync("patches")
    ? fs.readdirSync("patches").filter((file) => file.endsWith(".patch"))
    : [];
  const inputs = [
    "shadow-cljs.edn",
    "deps.edn",
    "bun.lock",
    ".clj-kondo/config/modules/config.edn",
    "resources/data_readers.clj",
    "frontend/build/build-cljs-release.js",
    ...patches.map((file) => `patches/${file}`),
    ...sources,
  ].sort(comparePaths);

  const env = { ...process.env };
  delete env.JAVA_TOOL_OPTIONS;
  delete env._JAVA_OPTIONS;
  const hash = createHash("sha256");
  hash.update(
    JSON.stringify([
      process.platform,
      process.arch,
      toolVersion("java", "-version", env),
      toolVersion("clojure", "--version", env),
      toolVersion("node", "--version", env),
      toolVersion("bun", "--version", env),
    ]),
  );
  for (const file of inputs) {
    const content = fs.readFileSync(file);
    hash.update(JSON.stringify([file, content.length, sha256(content)]));
  }
  return hash.digest("hex");
}

/** @param {unknown} value @returns {value is Record<string, unknown>} */
function isPlainRecord(value) {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  /** @type {unknown} */
  const prototype = Object.getPrototypeOf(value);
  return prototype === Object.prototype;
}

/** @param {string} file */
function isRelativePosixPath(file) {
  return (
    !file.includes("\\") &&
    !file.includes("\0") &&
    file
      .split("/")
      .every((part) => part !== "" && part !== "." && part !== "..")
  );
}

function outputPaths() {
  const files = listFiles(OUTPUT).sort(comparePaths);
  if (files.length === 0) {
    throw new Error(`No files in ${OUTPUT}`);
  }
  return files;
}

/** @param {string} file */
function outputDigest(file) {
  return sha256(fs.readFileSync(path.join(OUTPUT, file)));
}

/** @param {string} inputHash */
function verifyRelease(inputHash) {
  if (!fs.lstatSync(MANIFEST).isFile()) {
    throw new Error(`${MANIFEST} is not a regular file`);
  }
  /** @type {unknown} */
  const manifest = JSON.parse(fs.readFileSync(MANIFEST, "utf8"));
  if (
    !isPlainRecord(manifest) ||
    manifest.version !== 1 ||
    Object.keys(manifest).length !== 3 ||
    !isPlainRecord(manifest.files)
  ) {
    throw new Error("Invalid CLJS release manifest");
  }
  if (manifest.inputHash !== inputHash) {
    throw new Error("CLJS release input hash changed");
  }
  const expected = Object.entries(manifest.files);
  if (
    expected.length === 0 ||
    expected.some(
      ([file, digest]) =>
        !isRelativePosixPath(file) ||
        typeof digest !== "string" ||
        !SHA256.test(digest),
    )
  ) {
    throw new Error("Invalid file entries in CLJS release manifest");
  }
  const actual = outputPaths();
  expected.sort(([a], [b]) => comparePaths(a, b));
  if (
    actual.length !== expected.length ||
    expected.some(([file], index) => file !== actual[index])
  ) {
    throw new Error("CLJS release file set differs from the manifest");
  }
  for (const [file, digest] of expected) {
    if (outputDigest(file) !== digest) {
      throw new Error(`CLJS release file digest differs: ${file}`);
    }
  }
}

function main() {
  const inputHash = computeInputHash();
  if (process.argv[2] === "--print-input-hash") {
    process.stdout.write(`${inputHash}\n`);
    return;
  }
  if (process.env.REUSE_CLJS_RELEASE === "true") {
    try {
      verifyRelease(inputHash);
      process.stdout.write("Reusing verified CLJS release\n");
      return;
    } catch (error) {
      console.warn(
        `Rebuilding CLJS release: ${error instanceof Error ? error.message : String(error)}`,
      );
    }
  }

  fs.rmSync(MANIFEST, { recursive: true, force: true });
  fs.rmSync(OUTPUT, { recursive: true, force: true });
  execFileSync("node_modules/.bin/shadow-cljs", ["release", "app"], {
    stdio: "inherit",
  });
  const files = Object.fromEntries(
    outputPaths().map((file) => [file, outputDigest(file)]),
  );
  const tempDir = fs.mkdtempSync(`${MANIFEST}.`);
  const tempManifest = path.join(tempDir, "manifest.json");
  try {
    fs.writeFileSync(
      tempManifest,
      `${JSON.stringify({ version: 1, inputHash, files }, null, 2)}\n`,
    );
    fs.renameSync(tempManifest, MANIFEST);
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
}

main();
