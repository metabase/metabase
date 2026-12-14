import fs from "fs";
import os from "os";
import { join, resolve } from "path";

import { Extractor, ExtractorConfig } from "@microsoft/api-extractor";

const ROOT = resolve(__dirname, "../../..");
const CONFIG_DIR = join(ROOT, "enterprise/frontend/src/embedding-sdk-package");
const CONFIG_FILES = fs.globSync("*-api-extractor.json", { cwd: CONFIG_DIR });
const LOADER_ALIAS = "embedding/sdk-common/lib/get-sdk-loader-css";

it.each(CONFIG_FILES)("inlines internal SDK types with %s", (file) => {
  const tempDir = fs.mkdtempSync(join(os.tmpdir(), "sdk-api-extractor-"));
  try {
    const entryPoint = join(tempDir, "index.d.ts");
    const rollup = join(tempDir, "rollup.d.ts");
    fs.writeFileSync(
      entryPoint,
      `export type { SdkLoaderData } from "${LOADER_ALIAS}";`,
    );

    const configPath = join(CONFIG_DIR, file);
    const config = ExtractorConfig.prepare({
      configObject: {
        ...ExtractorConfig.loadFile(configPath),
        mainEntryPointFilePath: entryPoint,
        dtsRollup: { enabled: true, untrimmedFilePath: rollup },
      },
      configObjectFullPath: configPath,
      packageJsonFullPath: join(ROOT, "package.json"),
    });
    Extractor.invoke(config, {
      localBuild: true,
      messageCallback: (message) => {
        message.handled = true;
      },
    });

    const declaration = fs.readFileSync(rollup, "utf8");
    expect(declaration).not.toContain(LOADER_ALIAS);
    expect(declaration).toContain("export declare type SdkLoaderData");
  } finally {
    fs.rmSync(tempDir, { recursive: true, force: true });
  }
});
