const path = require("path");

const { rspack } = require("@rspack/core");

const { COMPRESSION_ASSET_TEST } = require("./release-compression");
const {
  emittedAssetPath,
} = require("./shared/rspack/copy-js-from-tmp-directory-plugin");

/** @param {import("@rspack/core").Configuration} config */
async function compile(config) {
  const compiler = rspack(config);
  try {
    /** @type {Promise<import("@rspack/core").Stats | undefined>} */
    const compilation = new Promise((resolve, reject) => {
      compiler.run((error, stats) => (error ? reject(error) : resolve(stats)));
    });
    const stats = await compilation;
    if (!stats) {
      throw new Error(`${config.name ?? "main"} compilation returned no stats`);
    }
    const output = stats.toString({ preset: "errors-warnings", timings: true });
    if (output) {
      const stream = stats.hasErrors() ? process.stderr : process.stdout;
      stream.write(`${output}\n`);
    }
    if (stats.hasErrors()) {
      throw new Error(`${config.name ?? "main"} compilation failed`);
    }
    return stats.compilation
      .getAssets()
      .filter(({ name }) => COMPRESSION_ASSET_TEST.test(name))
      .map(({ name }) => emittedAssetPath(compiler, name));
  } finally {
    /** @type {Promise<void>} */
    const close = new Promise((resolve, reject) => {
      compiler.close((error) => (error ? reject(error) : resolve()));
    });
    await close;
  }
}

async function main() {
  const send = process.send?.bind(process);
  if (!send) {
    throw new Error("Release compiler must run as a child process");
  }
  const configs = process.argv.slice(2).flatMap((file) => {
    /** @type {import('@rspack/core').Configuration | import('@rspack/core').Configuration[]} */
    const config = require(path.join(__dirname, "../..", file));
    return config;
  });
  /** @type {string[]} */
  const assets = [];
  for (const config of configs) {
    assets.push(...(await compile(config)));
  }
  /** @type {Promise<void>} */
  const report = new Promise((resolve, reject) => {
    send(assets, undefined, undefined, (/** @type {Error | null} */ error) =>
      error ? reject(error) : resolve(),
    );
  });
  await report;
}

main()
  .catch((/** @type {unknown} */ error) => {
    const message =
      error instanceof Error ? (error.stack ?? error.message) : String(error);
    process.stderr.write(`${message}\n`);
    process.exitCode = 1;
  })
  .finally(() => process.disconnect?.());
