const { fork } = require("child_process");
const os = require("os");
const path = require("path");

const { compressAssets } = require("./release-compression");
const { FONT_SUBSET_OPTIONS } = require("./shared/rspack/fonts");
const { prewarmFontSubsets } = require("./shared/rspack/prewarm-font-subsets");

async function main() {
  const requestedThreads = Number(process.env.RAYON_NUM_THREADS);
  const maxThreads =
    Number.isSafeInteger(requestedThreads) && requestedThreads > 0
      ? requestedThreads
      : Math.max(1, os.availableParallelism());
  const splitBuild =
    process.env.MB_EDITION === "ee" &&
    process.env.SKIP_EMBEDDING_SDK !== "true" &&
    maxThreads >= 2;
  const mainThreads = Math.ceil(maxThreads / 2);
  /** @type {Set<import('child_process').ChildProcess>} */
  const children = new Set();

  await prewarmFontSubsets({ ...FONT_SUBSET_OPTIONS, maxThreads });

  /**
   * @param {number} threads
   * @param {string[]} configs
   * @returns {{threads: number, assets: Promise<string[]>}}
   */
  function build(threads, configs) {
    /** @type {Promise<string[]>} */
    const assets = new Promise((resolve, reject) => {
      const child = fork(
        path.join(__dirname, "compile-release-js.js"),
        configs,
        {
          env: {
            ...process.env,
            NODE_ENV: process.env.NODE_ENV ?? "production",
            RAYON_NUM_THREADS: String(threads),
            COMPRESSION: "false",
          },
        },
      );
      children.add(child);
      /** @type {string[] | undefined} */
      let files;
      child.once(
        "message",
        /** @param {unknown} message */ (message) => {
          if (
            Array.isArray(message) &&
            message.every(
              (/** @type {unknown} */ file) => typeof file === "string",
            )
          ) {
            files = message;
          }
        },
      );
      child.once("error", reject);
      child.once("close", (code, signal) => {
        children.delete(child);
        if (code === 0 && files) {
          resolve(files);
        } else {
          reject(
            new Error(
              `${configs.join(", ")} did not finish (exit: ${signal ?? code})`,
            ),
          );
        }
      });
    });
    return { threads, assets };
  }

  try {
    const builds = splitBuild
      ? [
          build(mainThreads, ["rspack.main.config.js"]),
          build(maxThreads - mainThreads, [
            "rspack.iframe-sdk-embed.config.js",
            "rspack.embedding-sdk-bundle.config.js",
          ]),
        ]
      : [build(maxThreads, ["rspack.config.js"])];
    if (process.env.COMPRESSION === "false") {
      await Promise.all(builds.map(({ assets }) => assets));
    } else {
      await compressAssets(builds);
    }
  } finally {
    for (const child of children) {
      child.kill();
    }
  }
}

main().catch((/** @type {unknown} */ error) => {
  const message =
    error instanceof Error ? (error.stack ?? error.message) : String(error);
  process.stderr.write(`${message}\n`);
  process.exitCode = 1;
});
