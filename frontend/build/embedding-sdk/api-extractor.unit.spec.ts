import fs from "fs";
import os from "os";
import path from "path";

import { Extractor, ExtractorConfig } from "@microsoft/api-extractor";

const ROOT = path.resolve(__dirname, "../../..");
const CONFIG_DIR = path.join(
  ROOT,
  "enterprise/frontend/src/embedding-sdk-package",
);
const CONFIG_FILES = fs
  .readdirSync(CONFIG_DIR)
  .filter((file) => file.endsWith("-api-extractor.json"));
const LOADER_ALIAS = "embedding/sdk-common/lib/get-sdk-loader-css";

it.each(CONFIG_FILES)("inlines internal SDK types with %s", (file) => {
  const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), "sdk-api-extractor-"));
  try {
    const entryPoint = path.join(tempDir, "index.d.ts");
    const rollup = path.join(tempDir, "rollup.d.ts");
    fs.writeFileSync(
      entryPoint,
      `import type { SdkLoaderData } from "${LOADER_ALIAS}";
export type Example = { loader: SdkLoaderData };`,
    );

    const configPath = path.join(CONFIG_DIR, file);
    const configObject = ExtractorConfig.loadFile(configPath);
    configObject.mainEntryPointFilePath = entryPoint;
    if (configObject.dtsRollup) {
      configObject.dtsRollup.untrimmedFilePath = rollup;
    }
    const config = ExtractorConfig.prepare({
      configObject,
      configObjectFullPath: configPath,
      packageJsonFullPath: path.join(ROOT, "package.json"),
      projectFolderLookupToken: ROOT,
    });
    Extractor.invoke(config, {
      localBuild: true,
      messageCallback: (message) => {
        message.handled = true;
      },
    });

    const declaration = fs.readFileSync(rollup, "utf8");
    expect(declaration).not.toContain(LOADER_ALIAS);
    expect(declaration).toContain("export declare type Example");
    expect(declaration).toContain("loader: SdkLoaderData");
    expect(declaration).toContain("type SdkLoaderData =");
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
});
