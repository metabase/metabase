// @ts-check

const { createHash } = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");

const PLUGIN_NAME = "LocaleCatalogs";
const DEFAULT_LOCALES_DIR = path.resolve(
  __dirname,
  "../../../../../resources/frontend_client/app/locales",
);
const CHUNK_LOADER = path.resolve(
  __dirname,
  "../../../../src/metabase/utils/locale-catalog-chunk-loader.ts",
);

/**
 * @typedef {{
 *   filenames: Record<string, string>,
 *   basePrefix: string,
 *   localesDir: string,
 *   files: string[],
 *   directoryExists: boolean,
 * }} LocaleCatalogManifestData
 */

/**
 * @typedef {{
 *   manifest: LocaleCatalogManifestData,
 *   assets: [string, import('@rspack/core').sources.RawSource][],
 *   manifestAsset: import('@rspack/core').sources.RawSource | null,
 * }} LocaleCatalogSnapshot
 */

/** @type {WeakMap<import('@rspack/core').Compilation, LocaleCatalogManifestData>} */
const manifests = new WeakMap();

class LocaleCatalogs {
  /** @param {{ emit: boolean, basePrefix: string, localesDir?: string }} options */
  constructor({ emit, basePrefix, localesDir = DEFAULT_LOCALES_DIR }) {
    this.emit = emit;
    this.basePrefix = basePrefix;
    this.localesDir = path.resolve(localesDir);
    /** @type {LocaleCatalogSnapshot | null} */
    this.snapshot = null;
  }

  /** @param {import('@rspack/core').Compiler} compiler */
  apply(compiler) {
    const { emit, basePrefix, localesDir } = this;
    const { Compilation, sources } = compiler.webpack;
    const publicPath = String(compiler.options.output.publicPath ?? "");
    const localesPrefix = localesDir + path.sep;

    // Storybook copies resolve.alias but not plugins, so keep the swap local to Rspack.
    compiler.options.module.rules.push({
      test: (resource) => resource === CHUNK_LOADER,
      enforce: "pre",
      loader: require.resolve("../loaders/locale-catalog-manifest-loader"),
    });

    compiler.hooks.thisCompilation.tap(PLUGIN_NAME, (compilation) => {
      if (
        !canReuseSnapshot(this.snapshot, compiler, localesDir, localesPrefix)
      ) {
        this.snapshot = buildSnapshot({
          emit,
          basePrefix,
          localesDir,
          publicPath,
          RawSource: sources.RawSource,
        });
      }

      const { manifest, assets, manifestAsset } = this.snapshot;
      if (manifest.directoryExists) {
        compilation.contextDependencies.add(localesDir);
      } else {
        compilation.missingDependencies.add(localesDir);
      }
      for (const file of manifest.files) {
        compilation.fileDependencies.add(file);
      }
      manifests.set(compilation, manifest);

      if (!emit) {
        return;
      }

      compilation.hooks.processAssets.tap(
        {
          name: PLUGIN_NAME,
          stage: Compilation.PROCESS_ASSETS_STAGE_OPTIMIZE_HASH,
        },
        () => {
          for (const [filename, source] of assets) {
            compilation.emitAsset(filename, source, {
              immutable: true,
              minimized: true,
            });
          }
          if (manifestAsset) {
            compilation.emitAsset("locale-manifest.json", manifestAsset);
          }
        },
      );
    });
  }
}

/**
 * @param {LocaleCatalogSnapshot | null} snapshot
 * @param {import('@rspack/core').Compiler} compiler
 * @param {string} localesDir
 * @param {string} localesPrefix
 * @returns {snapshot is LocaleCatalogSnapshot}
 */
function canReuseSnapshot(snapshot, compiler, localesDir, localesPrefix) {
  if (!snapshot || !compiler.watchMode) {
    return false;
  }
  const { modifiedFiles, removedFiles } = compiler;
  if (!modifiedFiles && !removedFiles) {
    return false;
  }
  if (!snapshot.manifest.directoryExists && fs.existsSync(localesDir)) {
    return false;
  }
  return (
    !touchesLocales(modifiedFiles, localesDir, localesPrefix) &&
    !touchesLocales(removedFiles, localesDir, localesPrefix)
  );
}

/**
 * @param {ReadonlySet<string> | undefined} paths
 * @param {string} localesDir
 * @param {string} localesPrefix
 */
function touchesLocales(paths, localesDir, localesPrefix) {
  if (!paths) {
    return false;
  }
  for (const changed of paths) {
    if (changed === localesDir || changed.startsWith(localesPrefix)) {
      return true;
    }
  }
  return false;
}

/**
 * @param {{
 *   emit: boolean,
 *   basePrefix: string,
 *   localesDir: string,
 *   publicPath: string,
 *   RawSource: typeof import('@rspack/core').sources.RawSource,
 * }} options
 * @returns {LocaleCatalogSnapshot}
 */
function buildSnapshot({
  emit,
  basePrefix,
  localesDir,
  publicPath,
  RawSource,
}) {
  const localeFiles = listLocaleFiles(localesDir);
  const files = (localeFiles ?? []).map((file) => path.join(localesDir, file));
  /** @type {Record<string, string>} */
  const filenames = {};
  /** @type {[string, import('@rspack/core').sources.RawSource][]} */
  const assets = [];

  for (const file of files) {
    const json = fs.readFileSync(file, "utf8");
    const locale = path.basename(file, ".json");
    const hash = createHash("sha256").update(json).digest("hex").slice(0, 8);
    const filename = `locale-${locale}-json.${hash}.js`;
    filenames[locale] = filename;
    if (emit) {
      const payload = JSON.stringify(json)
        .replaceAll("\u2028", "\\u2028")
        .replaceAll("\u2029", "\\u2029");
      const script = `(globalThis.__METABASE_LOCALE_CATALOGS__=globalThis.__METABASE_LOCALE_CATALOGS__||{})[${JSON.stringify(filename)}]=JSON.parse(${payload});`;
      assets.push([filename, new RawSource(script)]);
    }
  }

  const urls = Object.fromEntries(
    Object.entries(filenames).map(([locale, filename]) => [
      locale,
      publicPath + filename,
    ]),
  );

  return {
    manifest: {
      filenames,
      basePrefix,
      localesDir,
      files,
      directoryExists: Boolean(localeFiles),
    },
    assets,
    manifestAsset: emit ? new RawSource(JSON.stringify(urls)) : null,
  };
}

/** @param {string} directory */
function listLocaleFiles(directory) {
  try {
    return fs
      .readdirSync(directory)
      .filter((file) => file.endsWith(".json"))
      .sort();
  } catch (error) {
    if (error instanceof Error && "code" in error && error.code === "ENOENT") {
      return undefined;
    }
    throw error;
  }
}

module.exports = { LocaleCatalogs, manifests };
