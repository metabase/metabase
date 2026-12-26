import { execFileSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

interface EntrypointStats {
  assets?: Array<{ name: string }>;
}

interface FixtureStats {
  entrypoints?: Record<string, EntrypointStats>;
}

function makeLargeModule(marker: string, minBytes: number): string {
  const line = `  "${marker}_" + "${"x".repeat(120)}",\n`;
  const count = Math.ceil(minBytes / line.length);
  return `export const payload = [\n${line.repeat(count)}].join("");\n`;
}

function makeLargeCss(className: string, minBytes: number): string {
  const line = `${className} { background-image: url("data:text/plain,${"a".repeat(120)}"); }\n`;
  const count = Math.ceil(minBytes / line.length);
  return line.repeat(count);
}

function writeFiles(rootDir: string, files: Record<string, string>): void {
  for (const [relPath, content] of Object.entries(files)) {
    const fullPath = path.join(rootDir, relPath);
    fs.mkdirSync(path.dirname(fullPath), { recursive: true });
    fs.writeFileSync(fullPath, content);
  }
}

function isFixtureStats(value: unknown): value is FixtureStats {
  if (typeof value !== "object" || value === null) {
    return false;
  }
  return "entrypoints" in value;
}

function compileFixture({
  rootDir,
  distDir,
  edition,
}: {
  rootDir: string;
  distDir: string;
  edition: "ee" | "oss";
}): FixtureStats {
  // Run Rspack outside Jest's module hooks so its ESM loads as it does in builds.
  const stdout = execFileSync(
    process.execPath,
    [
      path.join(__dirname, "main-split-chunks.fixture.js"),
      rootDir,
      distDir,
      edition,
    ],
    {
      encoding: "utf8",
      env: {
        ...process.env,
        WEBPACK_BUNDLE: "production",
        MB_EDITION: edition,
        COMPRESSION: "false",
        EMIT_BUNDLE_STATS: "false",
      },
    },
  );
  const parsed: unknown = JSON.parse(stdout);
  if (!isFixtureStats(parsed)) {
    throw new Error("Expected Rspack stats JSON with entrypoints");
  }
  return parsed;
}

function entryAssets(
  stats: FixtureStats,
  entryName: string,
  ext: ".js" | ".css",
): string[] {
  const assets = stats.entrypoints?.[entryName]?.assets;
  if (!assets) {
    throw new Error(`Expected entrypoint "${entryName}" in Rspack stats`);
  }
  return assets.map((asset) => asset.name).filter((name) => name.endsWith(ext));
}

function findEntryChunk(assets: string[], prefix: string): string {
  const match = assets.find((name) => name.startsWith(`${prefix}.`));
  if (!match) {
    throw new Error(`Expected chunk starting with "${prefix}." in ${assets}`);
  }
  return match;
}

function readAssetsContent(distDir: string, names: string[]): string {
  return names
    .map((name) => fs.readFileSync(path.join(distDir, name), "utf8"))
    .join("\n");
}

function createFixtureProject(): string {
  const rootDir = fs.mkdtempSync(
    path.join(os.tmpdir(), "rspack-split-chunks-"),
  );
  writeFiles(rootDir, {
    "src/shared-app.js": makeLargeModule("SHARED_APP_MARKER", 340_000),
    "src/sdk-shared.js": makeLargeModule("SDK_SHARED_MARKER", 340_000),
    "src/small-shared.js": makeLargeModule("SMALL_SHARED_MARKER", 200_000),
    "src/csp-bootstrap.js": makeLargeModule("CSP_BOOTSTRAP_MARKER", 340_000),
    "src/styles-runtime.js": makeLargeModule("STYLES_RUNTIME_MARKER", 340_000),
    "src/styles.css": ".mb-base-style { color: #111; }\n",
    "src/shared-app.css": makeLargeCss(".shared-app-css", 340_000),
    "src/async-only.js": `
      import "async-ui/index.css";
      ${makeLargeModule("ASYNC_ONLY_MARKER", 340_000)}
    `,
    "src/initial-and-async.js": makeLargeModule(
      "INITIAL_AND_ASYNC_MARKER",
      340_000,
    ),
    "src/styles-entry.js": `
      import "./styles.css";
      import { payload as stylesPayload } from "./styles-runtime";
      globalThis.__stylesEntry = stylesPayload.length;
    `,
    "node_modules/shared-vendor/package.json": JSON.stringify({
      type: "module",
    }),
    "node_modules/shared-vendor/index.js": makeLargeModule(
      "SHARED_VENDOR_MARKER",
      340_000,
    ),
    "node_modules/sdk-only-dep/index.js": makeLargeModule(
      "SDK_ONLY_DEP_MARKER",
      340_000,
    ),
    "node_modules/mcp-only-dep/index.js": makeLargeModule(
      "MCP_ONLY_DEP_MARKER",
      340_000,
    ),
    "node_modules/main-ui/index.css": ".main-vendor-css { color: #222; }\n",
    "node_modules/async-ui/index.css": ".async-vendor-css { color: #666; }\n",
    "node_modules/data-app-ui/index.css":
      ".data-app-vendor-css { color: #333; }\n",
    "node_modules/mcp-ui/index.css": ".mcp-vendor-css { color: #444; }\n",
    "src/app-main.js": `
      import "main-ui/index.css";
      import "./shared-app.css";
      import { payload as appPayload } from "./shared-app";
      import { payload as smallPayload } from "./small-shared";
      import { payload as stylesPayload } from "./styles-runtime";
      import { payload as vendorPayload } from "shared-vendor";
      globalThis.__appMain =
        appPayload.length +
        smallPayload.length +
        stylesPayload.length +
        vendorPayload.length;
      globalThis.__loadAsyncMain = () =>
        Promise.all([import("./async-only"), import("./initial-and-async")]);
    `,
    "src/app-public.js": `
      import "main-ui/index.css";
      import "./shared-app.css";
      import { payload as appPayload } from "./shared-app";
      import { payload as smallPayload } from "./small-shared";
      import { payload as vendorPayload } from "shared-vendor";
      globalThis.__appPublic = appPayload.length + smallPayload.length + vendorPayload.length;
      globalThis.__loadAsyncPublic = () => import("./async-only");
    `,
    "src/app-embed.js": `
      import "main-ui/index.css";
      import "./shared-app.css";
      import { payload as appPayload } from "./shared-app";
      import { payload as initialAndAsync } from "./initial-and-async";
      import { payload as vendorPayload } from "shared-vendor";
      globalThis.__appEmbed =
        appPayload.length + initialAndAsync.length + vendorPayload.length;
    `,
    "src/app-embed-sdk.js": `
      import "main-ui/index.css";
      import "./shared-app.css";
      import { payload as appPayload } from "./shared-app";
      import { payload as sdkShared } from "./sdk-shared";
      import { payload as vendorPayload } from "shared-vendor";
      import { payload as sdkOnly } from "sdk-only-dep";
      globalThis.__appEmbedSdk =
        appPayload.length +
        sdkShared.length +
        vendorPayload.length +
        sdkOnly.length;
    `,
    "src/app-data-app.js": `
      import "data-app-ui/index.css";
      import { payload as appPayload } from "./shared-app";
      import { payload as sdkShared } from "./sdk-shared";
      import { payload as vendorPayload } from "shared-vendor";
      import { payload as cspPayload } from "./csp-bootstrap";
      globalThis.__appDataApp =
        appPayload.length +
        sdkShared.length +
        vendorPayload.length +
        cspPayload.length;
    `,
    "src/data-app-vendors.js": `
      import "data-app-ui/index.css";
      import { payload as cspPayload } from "./csp-bootstrap";
      globalThis.__dataAppVendors = cspPayload.length;
    `,
    "src/app-embed-mcp.js": `
      import "mcp-ui/index.css";
      import { payload as appPayload } from "./shared-app";
      import { payload as sdkShared } from "./sdk-shared";
      import { payload as vendorPayload } from "shared-vendor";
      import { payload as mcpOnly } from "mcp-only-dep";
      globalThis.__appEmbedMcp =
        appPayload.length +
        sdkShared.length +
        vendorPayload.length +
        mcpOnly.length;
    `,
  });
  return rootDir;
}

describe("rspack.main.config.js splitChunks", () => {
  let rootDir: string;
  let eeDistDir: string;
  let eeStats: FixtureStats;
  let ossDistDir: string;
  let ossStats: FixtureStats;

  beforeAll(() => {
    rootDir = createFixtureProject();
    eeDistDir = path.join(rootDir, "dist-ee");
    ossDistDir = path.join(rootDir, "dist-oss");
    eeStats = compileFixture({ rootDir, distDir: eeDistDir, edition: "ee" });
    ossStats = compileFixture({ rootDir, distDir: ossDistDir, edition: "oss" });
  });

  afterAll(() => {
    if (rootDir) {
      fs.rmSync(rootDir, { recursive: true, force: true });
    }
  });

  it("extracts large shared app and vendor JS once across all six EE entries", () => {
    const jsFiles = fs
      .readdirSync(eeDistDir)
      .filter((name) => name.endsWith(".js"));
    const withSharedApp = jsFiles.filter((name) =>
      fs
        .readFileSync(path.join(eeDistDir, name), "utf8")
        .includes("SHARED_APP_MARKER"),
    );
    const withSharedVendor = jsFiles.filter((name) =>
      fs
        .readFileSync(path.join(eeDistDir, name), "utf8")
        .includes("SHARED_VENDOR_MARKER"),
    );

    expect(withSharedApp).toHaveLength(1);
    expect(withSharedVendor).toHaveLength(1);

    for (const entryName of [
      "app-main",
      "app-public",
      "app-embed",
      "app-embed-sdk",
      "app-data-app",
      "app-embed-mcp",
    ]) {
      const assets = entryAssets(eeStats, entryName, ".js");
      expect(assets).toContain(withSharedApp[0]);
      expect(assets).toContain(withSharedVendor[0]);
    }
  });

  it("extracts large shared JS once across OSS entries down to two shared entries", () => {
    const jsFiles = fs
      .readdirSync(ossDistDir)
      .filter((name) => name.endsWith(".js"));
    const withSharedApp = jsFiles.filter((name) =>
      fs
        .readFileSync(path.join(ossDistDir, name), "utf8")
        .includes("SHARED_APP_MARKER"),
    );
    const withSdkShared = jsFiles.filter((name) =>
      fs
        .readFileSync(path.join(ossDistDir, name), "utf8")
        .includes("SDK_SHARED_MARKER"),
    );

    expect(withSharedApp).toHaveLength(1);
    expect(withSdkShared).toHaveLength(1);

    for (const entryName of [
      "app-main",
      "app-public",
      "app-embed",
      "app-embed-sdk",
      "app-embed-mcp",
    ]) {
      expect(entryAssets(ossStats, entryName, ".js")).toContain(
        withSharedApp[0],
      );
    }

    for (const sdkEntry of ["app-embed-sdk", "app-embed-mcp"]) {
      expect(entryAssets(ossStats, sdkEntry, ".js")).toContain(
        withSdkShared[0],
      );
    }
    expect(entryAssets(ossStats, "app-main", ".js")).not.toContain(
      withSdkShared[0],
    );
  });

  it("splits subset-shared JS without leaking non-imported modules into app-main", () => {
    const jsFiles = fs
      .readdirSync(eeDistDir)
      .filter((name) => name.endsWith(".js"));
    const withSdkShared = jsFiles.filter((name) =>
      fs
        .readFileSync(path.join(eeDistDir, name), "utf8")
        .includes("SDK_SHARED_MARKER"),
    );

    expect(withSdkShared).toHaveLength(1);
    for (const sdkEntry of ["app-embed-sdk", "app-data-app", "app-embed-mcp"]) {
      expect(entryAssets(eeStats, sdkEntry, ".js")).toContain(withSdkShared[0]);
    }

    const mainJs = readAssetsContent(
      eeDistDir,
      entryAssets(eeStats, "app-main", ".js"),
    );
    expect(mainJs.includes("SDK_SHARED_MARKER")).toBe(false);
    expect(mainJs.includes("SDK_ONLY_DEP_MARKER")).toBe(false);
    expect(mainJs.includes("MCP_ONLY_DEP_MARKER")).toBe(false);
    expect(mainJs.includes("ASYNC_ONLY_MARKER")).toBe(false);
    expect(mainJs.includes("INITIAL_AND_ASYNC_MARKER")).toBe(false);

    const embedEntryChunk = findEntryChunk(
      entryAssets(eeStats, "app-embed", ".js"),
      "app-embed",
    );
    expect(
      fs
        .readFileSync(path.join(eeDistDir, embedEntryChunk), "utf8")
        .includes("INITIAL_AND_ASYNC_MARKER"),
    ).toBe(true);

    const sdkEntryChunk = findEntryChunk(
      entryAssets(eeStats, "app-embed-sdk", ".js"),
      "app-embed-sdk",
    );
    const mcpEntryChunk = findEntryChunk(
      entryAssets(eeStats, "app-embed-mcp", ".js"),
      "app-embed-mcp",
    );
    expect(
      fs
        .readFileSync(path.join(eeDistDir, sdkEntryChunk), "utf8")
        .includes("SDK_ONLY_DEP_MARKER"),
    ).toBe(true);
    expect(
      fs
        .readFileSync(path.join(eeDistDir, mcpEntryChunk), "utf8")
        .includes("MCP_ONLY_DEP_MARKER"),
    ).toBe(true);
  });

  it("keeps vendor and app CSS in their original stylesheets without emitting vendor JS", () => {
    const allFiles = fs.readdirSync(eeDistDir);
    const vendorCssFiles = allFiles.filter(
      (name) => name.startsWith("vendor.") && name.endsWith(".css"),
    );
    const vendorJsFiles = allFiles.filter(
      (name) => name.startsWith("vendor.") && name.endsWith(".js"),
    );

    expect(vendorCssFiles).toHaveLength(1);
    expect(vendorJsFiles).toHaveLength(0);

    const vendorCss = fs.readFileSync(
      path.join(eeDistDir, vendorCssFiles[0]),
      "utf8",
    );
    expect(vendorCss).toContain(".main-vendor-css");
    expect(vendorCss).not.toContain(".data-app-vendor-css");
    expect(vendorCss).not.toContain(".mcp-vendor-css");
    expect(vendorCss).not.toContain(".async-vendor-css");

    for (const mainEntry of [
      "app-main",
      "app-public",
      "app-embed",
      "app-embed-sdk",
    ]) {
      const cssAssets = entryAssets(eeStats, mainEntry, ".css");
      expect(cssAssets).toContain(vendorCssFiles[0]);
      // Shared non-vendor app CSS must stay inside each entry stylesheet, not split into shared CSS chunks.
      const ownCss = findEntryChunk(cssAssets, mainEntry);
      expect(cssAssets).toHaveLength(2);
      expect(fs.readFileSync(path.join(eeDistDir, ownCss), "utf8")).toContain(
        ".shared-app-css",
      );
    }

    const dataAppCssAssets = entryAssets(eeStats, "app-data-app", ".css");
    expect(dataAppCssAssets).not.toContain(vendorCssFiles[0]);
    const dataAppCss = readAssetsContent(eeDistDir, dataAppCssAssets);
    expect(dataAppCss).toContain(".data-app-vendor-css");
    expect(dataAppCss).not.toContain(".main-vendor-css");

    const mcpCssAssets = entryAssets(eeStats, "app-embed-mcp", ".css");
    expect(mcpCssAssets).not.toContain(vendorCssFiles[0]);
    const mcpCss = readAssetsContent(eeDistDir, mcpCssAssets);
    expect(mcpCss).toContain(".mcp-vendor-css");
    expect(mcpCss).not.toContain(".main-vendor-css");
  });

  it("keeps styles and data-app-vendors out of shared JS splitting", () => {
    const dataAppVendorAssets = entryAssets(eeStats, "data-app-vendors", ".js");
    expect(dataAppVendorAssets).toHaveLength(2);
    expect(
      dataAppVendorAssets.some((name) => name.startsWith("runtime.")),
    ).toBe(true);
    const dataAppVendorChunk = findEntryChunk(
      dataAppVendorAssets,
      "data-app-vendors",
    );
    expect(
      fs
        .readFileSync(path.join(eeDistDir, dataAppVendorChunk), "utf8")
        .includes("CSP_BOOTSTRAP_MARKER"),
    ).toBe(true);

    const stylesAssets = entryAssets(eeStats, "styles", ".js");
    expect(stylesAssets).toHaveLength(2);
    expect(stylesAssets.some((name) => name.startsWith("runtime."))).toBe(true);
    const stylesChunk = findEntryChunk(stylesAssets, "styles");
    expect(
      fs
        .readFileSync(path.join(eeDistDir, stylesChunk), "utf8")
        .includes("STYLES_RUNTIME_MARKER"),
    ).toBe(true);
  });

  it("keeps small shared JS below the 300 kB threshold inside each entry chunk", () => {
    const mainAssets = entryAssets(eeStats, "app-main", ".js");
    const publicAssets = entryAssets(eeStats, "app-public", ".js");
    const sharedOnlyMainAndPublic = mainAssets.filter(
      (name) =>
        publicAssets.includes(name) &&
        !entryAssets(eeStats, "app-embed", ".js").includes(name),
    );
    expect(sharedOnlyMainAndPublic).toEqual([]);

    const mainEntryChunk = findEntryChunk(mainAssets, "app-main");
    const publicEntryChunk = findEntryChunk(publicAssets, "app-public");
    expect(
      fs
        .readFileSync(path.join(eeDistDir, mainEntryChunk), "utf8")
        .includes("SMALL_SHARED_MARKER"),
    ).toBe(true);
    expect(
      fs
        .readFileSync(path.join(eeDistDir, publicEntryChunk), "utf8")
        .includes("SMALL_SHARED_MARKER"),
    ).toBe(true);
  });
});
