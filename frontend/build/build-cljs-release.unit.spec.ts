import { execFileSync } from "child_process";
import { createHash } from "crypto";
import fs from "fs";
import os from "os";
import path from "path";

const BUILDER = "frontend/build/build-cljs-release.js";
const OUTPUT = "target/cljs_release";
const MANIFEST = `${OUTPUT}.manifest.json`;
const SOURCE = "src/app.cljs";
const OUTPUT_FILES = {
  "app.js": "compiled app",
  "maps/app.js.map": "source map",
};

let repo: string;

function write(relativePath: string, content: string, mode?: number) {
  const file = path.join(repo, relativePath);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, content, { mode });
}

beforeEach(() => {
  repo = fs.mkdtempSync(path.join(os.tmpdir(), "cljs-release-test-"));
  write(
    BUILDER,
    fs.readFileSync(path.join(__dirname, "build-cljs-release.js"), "utf8"),
  );
  for (const input of [
    "shadow-cljs.edn",
    "deps.edn",
    "bun.lock",
    ".clj-kondo/config/modules/config.edn",
    "resources/data_readers.clj",
    "dev/shadow/hooks.clj",
    SOURCE,
  ]) {
    write(input, `contents of ${input}`);
  }
  for (const tool of ["java", "clojure", "bun"]) {
    write(`bin/${tool}`, `#!/bin/sh\necho '${tool} version 1'\n`, 0o755);
  }
  write(
    "node_modules/.bin/shadow-cljs",
    `#!/bin/sh
set -eu
[ "$*" = 'release app' ]
[ ! -e '${OUTPUT}' ]
[ ! -e '${MANIFEST}' ]
echo built >> build-runs
mkdir -p '${OUTPUT}/maps'
${Object.entries(OUTPUT_FILES)
  .map(([file, content]) => `printf '%s' '${content}' > '${OUTPUT}/${file}'`)
  .join("\n")}
`,
    0o755,
  );
});

afterEach(() => {
  fs.rmSync(repo, { recursive: true, force: true });
});

function run(args: string[], reuse?: string) {
  const env: NodeJS.ProcessEnv = {
    ...process.env,
    PATH: `${repo}/bin${path.delimiter}${process.env.PATH}`,
    REUSE_CLJS_RELEASE: reuse,
  };
  return execFileSync(process.execPath, [BUILDER, ...args], {
    cwd: repo,
    env,
    encoding: "utf8",
    stdio: "pipe",
  }).trim();
}

function expectFreshRelease(runs: number) {
  expect(fs.readFileSync(path.join(repo, "build-runs"), "utf8")).toBe(
    "built\n".repeat(runs),
  );
  const inputHash = run(["--print-input-hash"]);
  expect(inputHash).toMatch(/^[a-f0-9]{64}$/);
  const manifest: unknown = JSON.parse(
    fs.readFileSync(path.join(repo, MANIFEST), "utf8"),
  );
  expect(manifest).toEqual({
    version: 1,
    inputHash,
    files: Object.fromEntries(
      Object.entries(OUTPUT_FILES).map(([file, content]) => {
        expect(fs.readFileSync(path.join(repo, OUTPUT, file), "utf8")).toBe(
          content,
        );
        return [file, createHash("sha256").update(content).digest("hex")];
      }),
    ),
  });
  expect(fs.readdirSync(path.join(repo, OUTPUT)).sort()).toEqual([
    "app.js",
    "maps",
  ]);
}

it.each([undefined, "false"])(
  "rebuilds without opt-in (%s) even when a valid release exists",
  (reuse) => {
    write(`${OUTPUT}/stale.js`, "old build");
    run([]);
    expectFreshRelease(1);
    run([], reuse);
    expectFreshRelease(2);
  },
);

it("reuses a verified release without touching its files", () => {
  run([]);
  const files = [
    ...Object.keys(OUTPUT_FILES).map((file) => `${OUTPUT}/${file}`),
    MANIFEST,
  ];
  for (const file of files) {
    fs.utimesSync(path.join(repo, file), 1000, 1000);
  }
  run([], "true");
  expectFreshRelease(1);
  for (const file of files) {
    expect(fs.statSync(path.join(repo, file)).mtimeMs).toBe(1000000);
  }
});

it.each([
  ["changed source", () => write(SOURCE, "different source")],
  ["changed data readers", () => write("resources/data_readers.clj", "{}")],
  ["missing output", () => fs.unlinkSync(path.join(repo, OUTPUT, "app.js"))],
  ["extra output", () => write(`${OUTPUT}/extra.js`, "extra")],
  ["corrupted output", () => write(`${OUTPUT}/app.js`, "compiled App")],
  [
    "symlinked output",
    () => {
      write("copy.js", OUTPUT_FILES["app.js"]);
      fs.unlinkSync(path.join(repo, OUTPUT, "app.js"));
      fs.symlinkSync(
        path.join(repo, "copy.js"),
        path.join(repo, OUTPUT, "app.js"),
      );
    },
  ],
  ["missing manifest", () => fs.unlinkSync(path.join(repo, MANIFEST))],
  ["malformed JSON", () => write(MANIFEST, "{")],
  [
    "invalid manifest",
    () =>
      write(
        MANIFEST,
        JSON.stringify({
          version: 1,
          inputHash: run(["--print-input-hash"]),
          files: { "../app.js": "not a digest" },
        }),
      ),
  ],
] satisfies [string, () => void][])(
  "cleans and rebuilds on %s",
  (_name, invalidate) => {
    run([]);
    invalidate();
    run([], "true");
    expectFreshRelease(2);
    run([], "true");
    expectFreshRelease(2);
  },
);
