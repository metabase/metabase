import fs from "fs";
import os from "os";
import path from "path";
import zlib from "zlib";

import { compressAssets } from "./release-compression";
import fontSubsetLoader from "./shared/rspack/loaders/font-subset-loader";
import { prewarmFontSubsets } from "./shared/rspack/prewarm-font-subsets";

let tmp: string;

beforeEach(() => {
  tmp = fs.mkdtempSync(path.join(os.tmpdir(), "release-js-"));
});

afterEach(() => {
  jest.restoreAllMocks();
  fs.rmSync(tmp, { recursive: true, force: true });
});

it("compresses eligible assets at release quality and removes inefficient sidecars", async () => {
  const raw = Array.from(
    { length: 2048 },
    (_, index) =>
      `export const test${index} = 'entry${index % 173}, group${index % 13}, item${index % 71}';\n`,
  ).join("");
  const eligible = ["bundle.js", "styles.css", "asset.svg", "empty.js"];
  const ignored = ["bundle.js.map", "font.woff2", "manifest.json", "a.html"];
  const files = [...eligible, ...ignored, "tiny.js"].map((name) => {
    const file = path.join(tmp, name);
    fs.writeFileSync(
      file,
      name === "empty.js" ? "" : name === "tiny.js" ? "x" : raw,
    );
    return file;
  });
  const tiny = path.join(tmp, "tiny.js");
  fs.writeFileSync(`${tiny}.br`, "stale");
  fs.writeFileSync(`${tiny}.gz`, "stale");

  await compressAssets([{ threads: 2, assets: Promise.resolve(files) }]);

  for (const name of eligible) {
    const file = path.join(tmp, name);
    const input = new Uint8Array(fs.readFileSync(file));
    const gzip = new Uint8Array(fs.readFileSync(`${file}.gz`));
    const brotli = new Uint8Array(fs.readFileSync(`${file}.br`));
    expect(new Uint8Array(zlib.gunzipSync(gzip))).toEqual(input);
    expect(new Uint8Array(zlib.brotliDecompressSync(brotli))).toEqual(input);
    expect(gzip).toEqual(
      new Uint8Array(
        zlib.gzipSync(input, { level: zlib.constants.Z_MAX_LEVEL }),
      ),
    );
    expect(brotli).toEqual(
      new Uint8Array(
        zlib.brotliCompressSync(input, {
          params: {
            [zlib.constants.BROTLI_PARAM_QUALITY]: 10,
            [zlib.constants.BROTLI_PARAM_SIZE_HINT]: input.length,
          },
        }),
      ),
    );
  }
  for (const name of [...ignored, "tiny.js"]) {
    expect(fs.existsSync(path.join(tmp, `${name}.gz`))).toBe(false);
    expect(fs.existsSync(path.join(tmp, `${name}.br`))).toBe(false);
  }
});

it("removes sidecars even when compression saves some space but less than 20%", async () => {
  const file = path.join(tmp, "marginal.js");
  const input = Uint8Array.from(
    { length: 96 },
    (_, index) => 32 + (index % 64),
  );
  for (const [extension, compressed] of [
    ["gz", zlib.gzipSync(input, { level: zlib.constants.Z_MAX_LEVEL })],
    [
      "br",
      zlib.brotliCompressSync(input, {
        params: {
          [zlib.constants.BROTLI_PARAM_QUALITY]: 10,
          [zlib.constants.BROTLI_PARAM_SIZE_HINT]: input.length,
        },
      }),
    ],
  ] as const) {
    expect(compressed.length / input.length).toBeGreaterThan(0.8);
    expect(compressed.length / input.length).toBeLessThan(1);
    fs.writeFileSync(`${file}.${extension}`, "stale");
  }
  fs.writeFileSync(file, input);

  await compressAssets([{ threads: 2, assets: Promise.resolve([file]) }]);

  expect(fs.existsSync(`${file}.gz`)).toBe(false);
  expect(fs.existsSync(`${file}.br`)).toBe(false);
});

it("publishes each cold font chunk once, identically to the standalone loader, and leaves warm chunks untouched", async () => {
  const fontsDir = path.join(tmp, "fonts");
  const outputDir = path.join(tmp, "prewarm");
  const standaloneDir = path.join(tmp, "standalone");
  for (const family of ["Lato", "Other"]) {
    fs.mkdirSync(path.join(fontsDir, family), { recursive: true });
    fs.copyFileSync(
      path.join(__dirname, "../fonts/Lato/lato-v16-latin-regular.woff2"),
      path.join(fontsDir, family, "regular.woff2"),
    );
  }
  const rename = jest.spyOn(fs, "renameSync");
  const options = { fontsDir, outputDir, maxThreads: 2 };

  await prewarmFontSubsets(options);

  const destinations = rename.mock.calls.map(([, target]) => String(target));
  expect(destinations).toHaveLength(8);
  expect(new Set(destinations).size).toBe(8);
  const markers = destinations.filter((target) => target.endsWith(".woff2"));
  expect(markers).toHaveLength(4);
  for (const marker of markers.filter((file) =>
    path.dirname(file).endsWith("Lato"),
  )) {
    for (const extension of [".woff", ".ttf"]) {
      const fallback = marker.replace(/\.woff2$/, extension);
      const publishedAt = destinations.indexOf(fallback);
      expect(publishedAt).toBeGreaterThanOrEqual(0);
      expect(publishedAt).toBeLessThan(destinations.indexOf(marker));
    }
  }
  rename.mockClear();
  await prewarmFontSubsets(options);
  expect(rename).not.toHaveBeenCalled();

  const css = await new Promise<string>((resolve, reject) => {
    fontSubsetLoader.call({
      async: () => (error, result) => {
        if (error || result === undefined) {
          reject(error ?? new Error("Font loader returned no CSS"));
        } else {
          resolve(result);
        }
      },
      getOptions: () => ({ fontsDir, outputDir: standaloneDir }),
      emitFile: () => undefined,
      addDependency: () => undefined,
      addContextDependency: () => undefined,
    });
  });
  const files = [...css.matchAll(/url\("~generated-fonts\/([^"]+)"\)/g)].map(
    ([, file]) => file,
  );
  expect(files.sort()).toEqual(
    destinations
      .map((destination) => path.relative(outputDir, destination))
      .sort(),
  );
  for (const file of files) {
    expect(fs.readFileSync(path.join(outputDir, file))).toEqual(
      fs.readFileSync(path.join(standaloneDir, file)),
    );
  }
});
