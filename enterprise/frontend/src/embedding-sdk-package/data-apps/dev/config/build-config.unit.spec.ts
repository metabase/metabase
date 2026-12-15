import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";

import { build } from "vite";

import {
  DATA_APP_ENTRY,
  DATA_APP_EXTERNALS,
  DATA_APP_FACTORY_GLOBAL,
  DATA_APP_GLOBALS,
} from "../constants/bundle";

import {
  dataAppBuildPlugins,
  dataAppLibBuild,
  dataAppOutDir,
} from "./build-config";

describe("dataAppOutDir", () => {
  it("builds into dist/ by default", () => {
    expect(dataAppOutDir({})).toBe("dist");
  });

  it("builds into the outDir the user passes", () => {
    expect(dataAppOutDir({ build: { outDir: "build" } })).toBe("build");
  });
});

interface ProcessWithBuiltins {
  getBuiltinModule(id: "node:module"): {
    createRequire(path: string): (id: string) => unknown;
  };
}

// Vite is ESM-only. The harness runner loads it with Node's `require`, but
// Jest's own runner can't, so there it comes from Node's `require` directly.
// Jest swaps `node:module` for its own copy, hence `process.getBuiltinModule`.
jest.mock("vite", () => {
  try {
    return jest.requireActual("vite");
  } catch {
    // The installed @types/node predates `getBuiltinModule` (Node 22.3).
    return (process as NodeJS.Process & ProcessWithBuiltins)
      .getBuiltinModule("node:module")
      .createRequire(`${process.cwd()}/`)("vite");
  }
});

const STRAY_REQUIRE_CALL = /(?<![\w$.])require\s*\(/;

// The data-app frame defines each external as a global and nothing else: no
// `require`, `module` or `exports`.
const HOST_REACT = { useState: () => "host useState" };
const HOST_SDK = { name: "host sdk" };

const commonJsPackage = (name: string, files: Record<string, string>) => ({
  [`node_modules/${name}/package.json`]: JSON.stringify({
    name,
    main: "index.js",
  }),
  ...Object.fromEntries(
    Object.entries(files).map(([file, source]) => [
      `node_modules/${name}/${file}`,
      source,
    ]),
  ),
});

// Shaped like `use-sync-external-store`: the entry requires a file of its own,
// which requires React.
const REQUIRES_REACT_AND_SDK = commonJsPackage("requires-react-and-sdk", {
  "index.js": `module.exports = require("./cjs/read.js");`,
  "cjs/read.js": `var React = require("react");
var sdk = require("@metabase/embedding-sdk-react");
exports.read = function () { return [React.useState(), sdk.name]; };`,
});

const REQUIRES_EXTERNAL_MODULE = commonJsPackage("requires-external-module", {
  "index.js": `var lodash = require("lodash");
exports.read = function () { return lodash; };`,
});

const appEntry = (packageName: string) =>
  `import { read } from "${packageName}";
export default function createDataApp() { return read(); }`;

interface SetupOpts {
  files: Record<string, string>;
  /** Modules the app's own config keeps external, besides the data-app ones. */
  extraExternals?: string[];
}

const setup = async ({ files, extraExternals = [] }: SetupOpts) => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "data-app-build-"));

  Object.entries(files).forEach(([file, source]) => {
    fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true });
    fs.writeFileSync(path.join(root, file), source);
  });

  const libBuild = dataAppLibBuild("index.js");

  try {
    const result = await build({
      root,
      configFile: false,
      logLevel: "silent",
      plugins: dataAppBuildPlugins(),
      build: {
        write: false,
        ...libBuild,
        rollupOptions: {
          ...libBuild.rollupOptions,
          external: [...DATA_APP_EXTERNALS, ...extraExternals],
        },
      },
    });

    const [output] = Array.isArray(result) ? result : [result];
    const chunk =
      "output" in output
        ? output.output.find((item) => item.type === "chunk")
        : undefined;

    return chunk?.code ?? "";
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
};

const runInDataAppFrame = (code: string): unknown => {
  const createDataApp = vm.runInNewContext(
    `${code}\n${DATA_APP_FACTORY_GLOBAL}`,
    {
      [DATA_APP_GLOBALS.react]: HOST_REACT,
      [DATA_APP_GLOBALS["@metabase/embedding-sdk-react"]]: HOST_SDK,
    },
  );

  return createDataApp();
};

describe("data-app bundle with CommonJS dependencies", () => {
  it("lets a CommonJS dependency require React and the SDK from the host globals", async () => {
    const code = await setup({
      files: {
        [DATA_APP_ENTRY]: appEntry("requires-react-and-sdk"),
        ...REQUIRES_REACT_AND_SDK,
      },
    });

    expect(code).not.toMatch(STRAY_REQUIRE_CALL);
    expect(runInDataAppFrame(code)).toEqual(["host useState", "host sdk"]);
  });

  it("throws at run time when a dependency requires a module the frame doesn't provide", async () => {
    const code = await setup({
      files: {
        [DATA_APP_ENTRY]: appEntry("requires-external-module"),
        ...REQUIRES_EXTERNAL_MODULE,
      },
      extraExternals: ["lodash"],
    });

    expect(() => runInDataAppFrame(code)).toThrow(
      `Data apps can't require "lodash".`,
    );
  });

  it("adds no require helper to an app without CommonJS dependencies", async () => {
    const code = await setup({
      files: {
        [DATA_APP_ENTRY]: `import { useState } from "react";
export default function createDataApp() { return useState(); }`,
      },
    });

    expect(code).not.toContain("Data apps can't require");
    expect(runInDataAppFrame(code)).toBe("host useState");
  });
});
