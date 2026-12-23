import fs from "fs";
import os from "os";
import path from "path";

import * as fontUtils from "../fonts";

import fontSubsetLoader from "./font-subset-loader";

jest.mock("../fonts", () => {
  const fonts = jest.requireActual<typeof fontUtils>("../fonts");
  return {
    ...fonts,
    generateFontChunk: jest.fn(
      async (...args: Parameters<typeof fonts.generateFontChunk>) => {
        await bothReadSource.promise;
        return fonts.generateFontChunk(...args);
      },
    ),
  };
});

const bothReadSource = Promise.withResolvers<void>();

it("subsets each chunk once for concurrent callers of the same destination", async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "font-subsets-"));
  const fontsDir = path.join(tmp, "fonts");
  const outputDir = path.join(tmp, "output");
  const source = path.join(fontsDir, "Lato/lato-v16-latin-regular.woff2");
  fs.mkdirSync(path.dirname(source), { recursive: true });
  fs.copyFileSync(
    path.join(__dirname, "../../../../fonts/Lato", path.basename(source)),
    source,
  );

  const subset = jest.mocked(fontUtils.generateFontChunk);
  let sourceReads = 0;
  const load = async () => {
    const dependencies = new Set<string>();
    const contexts = new Set<string>();
    const css = await new Promise<string>((resolve, reject) => {
      fontSubsetLoader.call({
        async: () => (error, result) => {
          if (error || result === undefined) {
            reject(error ?? new Error("Font loader returned no CSS"));
          } else {
            resolve(result);
          }
        },
        getOptions: () => ({ fontsDir, outputDir }),
        emitFile: () => undefined,
        addDependency: (file: string) => {
          dependencies.add(file);
          // Each caller registers the face for metadata and again for subsetting.
          if (file === source && ++sourceReads === 4) {
            bothReadSource.resolve();
          }
        },
        addContextDependency: (dir: string) => contexts.add(dir),
      });
    });
    expect(dependencies).toEqual(
      new Set([require.resolve("../fonts"), source]),
    );
    expect(contexts).toEqual(new Set([fontsDir]));
    const files = [...css.matchAll(/url\("~generated-fonts\/([^\"]+)"\)/g)].map(
      ([, file]) => fs.readFileSync(path.join(outputDir, file)),
    );
    expect(files.map((file) => file.subarray(0, 4).toString("hex"))).toEqual([
      "774f4632",
      "774f4646",
      "00010000",
      "774f4632",
      "774f4646",
      "00010000",
    ]);
    return { css, files };
  };
  try {
    const [main, sdk] = await Promise.all([load(), load()]);
    expect(main).toEqual(sdk);
    expect(subset).toHaveBeenCalledTimes(2);
    expect(await load()).toEqual(main);
    expect(subset).toHaveBeenCalledTimes(2);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
