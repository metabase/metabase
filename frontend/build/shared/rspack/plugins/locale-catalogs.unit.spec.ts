import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { runInNewContext } from "node:vm";

const CATALOG = { headers: { language: "pt-br" }, text: "a\u2028b\u2029c" };

let root: string;
let localesDir: string;
let output: string;

beforeEach(() => {
  root = fs.realpathSync(
    fs.mkdtempSync(path.join(os.tmpdir(), "locale-catalogs-")),
  );
  localesDir = path.join(root, "locales");
  output = path.join(root, "dist");
  const loader = path.resolve(
    __dirname,
    "../../../../src/metabase/utils/locale-catalog-chunk-loader.ts",
  );
  fs.writeFileSync(
    path.join(root, "index.js"),
    `export { loadLocaleCatalog } from ${JSON.stringify(loader)};`,
  );
});

afterEach(() => {
  fs.rmSync(root, { recursive: true });
});

interface BuildOpts {
  emit?: boolean;
  publicPath?: string;
  watchAction?: "edit-and-add" | "unrelated-edit";
}

interface BuildResult {
  tracksLocales: boolean;
  tracksMissing: boolean;
  scripts: { name: string; immutable?: boolean; minimized?: boolean }[];
  initialScripts?: string[];
  localeReads: number;
  buildCount: number;
}

function build({
  emit = true,
  publicPath = "app/dist/",
  watchAction,
}: BuildOpts = {}): BuildResult {
  // Run Rspack outside Jest's module hooks so its ESM loads as it does in builds.
  const stdout = execFileSync(
    process.execPath,
    [
      path.join(__dirname, "locale-catalogs.fixture.js"),
      root,
      emit ? "app" : "sdk",
      publicPath,
      ...(watchAction ? [watchAction] : []),
    ],
    { encoding: "utf8", timeout: 30000 },
  );
  // Fixture stdout is always a JSON-serialized BuildResult.
  return JSON.parse(stdout) as BuildResult;
}

function writeCatalog(locale: string, catalog = CATALOG) {
  fs.mkdirSync(localesDir, { recursive: true });
  fs.writeFileSync(
    path.join(localesDir, `${locale}.json`),
    JSON.stringify(catalog),
  );
}

function readAsset(name: string) {
  return fs.readFileSync(path.join(output, name), "utf8");
}

function catalogScripts() {
  return fs
    .readdirSync(output)
    .filter((file) => /^locale-.*\.js$/.test(file))
    .sort();
}

it("emits standalone immutable scripts and a sorted backend manifest only in the app", () => {
  writeCatalog("pt_BR");
  writeCatalog("de");
  const publicPath = "http://localhost:8080/app/dist/";
  const stats = build({ publicPath });

  const [de, ptBR] = catalogScripts();
  expect(catalogScripts()).toEqual([
    expect.stringMatching(/^locale-de-json\.[0-9a-f]{8}\.js$/),
    expect.stringMatching(/^locale-pt_BR-json\.[0-9a-f]{8}\.js$/),
  ]);
  expect(readAsset("locale-manifest.json")).toBe(
    JSON.stringify({ de: publicPath + de, pt_BR: publicPath + ptBR }),
  );
  expect(stats).toMatchObject({
    tracksLocales: true,
    tracksMissing: false,
    scripts: expect.arrayContaining([
      { name: de, immutable: true, minimized: true },
      { name: ptBR, immutable: true, minimized: true },
    ]),
  });
  expect(fs.existsSync(path.join(output, `${ptBR}.map`))).toBe(false);

  const script = readAsset(ptBR);
  expect(script).toContain("\\u2028");
  expect(script).toContain("\\u2029");
  expect(script).not.toMatch(/[\u2028\u2029]/u);
  const globals = {};
  runInNewContext(script, globals);
  expect(globals).toEqual({
    __METABASE_LOCALE_CATALOGS__: { [ptBR]: CATALOG },
  });
  expect(readAsset("main.js")).toContain(ptBR);

  build({ emit: false });
  expect(catalogScripts()).toEqual([]);
  expect(fs.existsSync(path.join(output, "locale-manifest.json"))).toBe(false);
  expect(readAsset("main.js")).toContain(ptBR);
  expect(readAsset("main.js")).toContain("../dist/");
});

it.each([false, true])(
  "emits an empty manifest with a missing or empty directory (exists: %s)",
  (exists) => {
    if (exists) {
      fs.mkdirSync(localesDir);
    }
    const stats = build();
    expect(stats.tracksLocales).toBe(exists);
    expect(stats.tracksMissing).toBe(!exists);
    expect(catalogScripts()).toEqual([]);
    expect(readAsset("locale-manifest.json")).toBe("{}");
  },
);

it("updates emitted scripts and the injected manifest when locales are edited or added in watch mode", () => {
  writeCatalog("de");
  const stats = build({ watchAction: "edit-and-add" });
  const initialFilename = stats.initialScripts?.[0];
  expect(initialFilename).toMatch(/^locale-de-json\.[0-9a-f]{8}\.js$/);

  const [deFilename, frFilename] = catalogScripts();
  expect(catalogScripts()).toHaveLength(2);
  expect(deFilename).not.toBe(initialFilename);
  expect(frFilename).toMatch(/^locale-fr-json\.[0-9a-f]{8}\.js$/);
  expect(readAsset("locale-manifest.json")).toBe(
    JSON.stringify({
      de: "app/dist/" + deFilename,
      fr: "app/dist/" + frFilename,
    }),
  );
  expect(readAsset(deFilename)).toContain("changed");
  expect(readAsset(frFilename)).toContain("bonjour");
  expect(readAsset("main.js")).toContain(deFilename);
  expect(readAsset("main.js")).toContain(frFilename);
  expect(readAsset("main.js")).not.toContain(initialFilename);
});

it("reuses cached locale catalogs on unrelated watch rebuilds", () => {
  writeCatalog("de");
  const stats = build({ watchAction: "unrelated-edit" });
  expect(stats.buildCount).toBeGreaterThanOrEqual(2);
  expect(stats.localeReads).toBe(1);
  expect(catalogScripts()).toHaveLength(1);
  expect(readAsset("main.js")).toContain(catalogScripts()[0]);
});
