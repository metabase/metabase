const fs = require("fs");
const { Worker, parentPort } = require("worker_threads");
const zlib = require("zlib");

const COMPRESSION_ASSET_TEST = /\.(js|css|svg)$/;
const MIN_RATIO = 0.8;
const BROTLI_WEIGHT = 15;

/** @typedef {{file: string, format: "br" | "gz", weight: number}} CompressionJob */

/** @param {CompressionJob} job */
function compressFile({ file, format }) {
  const buf = fs.readFileSync(file);
  const compressed =
    format === "br"
      ? zlib.brotliCompressSync(buf, {
          params: {
            [zlib.constants.BROTLI_PARAM_QUALITY]: 10,
            [zlib.constants.BROTLI_PARAM_SIZE_HINT]: buf.length,
          },
        })
      : zlib.gzipSync(buf, { level: zlib.constants.Z_MAX_LEVEL });
  const sidecar = `${file}.${format}`;
  if (buf.length === 0 || compressed.length / buf.length < MIN_RATIO) {
    fs.writeFileSync(sidecar, compressed);
  } else {
    fs.rmSync(sidecar, { force: true });
  }
}

/** @param {{threads: number, assets: Promise<string[]>}[]} builds */
async function compressAssets(builds) {
  /** @type {PromiseWithResolvers<void>} */
  const { promise, resolve, reject } = Promise.withResolvers();
  /** @type {Set<Worker>} */
  const workers = new Set();
  /** @type {Worker[]} */
  const idle = [];
  /** @type {CompressionJob[]} */
  const queue = [];
  let availableThreads = 0;
  let buildsRemaining = builds.length;
  let running = 0;
  let stopped = false;

  function dispatch() {
    if (stopped) {
      return;
    }
    while (queue.length && running < availableThreads) {
      const worker = idle.pop() ?? startWorker();
      worker.postMessage(queue.pop());
      running++;
    }
    if (!buildsRemaining && !running && !queue.length) {
      resolve();
    }
  }

  function startWorker() {
    const worker = new Worker(__filename);
    workers.add(worker);
    worker.on("message", () => {
      idle.push(worker);
      running--;
      try {
        dispatch();
      } catch (error) {
        reject(error);
      }
    });
    worker.once("error", reject);
    worker.once("exit", (code) => {
      workers.delete(worker);
      if (!stopped) {
        reject(new Error(`Compression worker exited with code ${code}`));
      }
    });
    return worker;
  }

  for (const { threads, assets } of builds) {
    assets
      .then((files) => {
        if (stopped) {
          return;
        }
        buildsRemaining--;
        availableThreads += threads;
        for (const file of files.filter((file) =>
          COMPRESSION_ASSET_TEST.test(file),
        )) {
          const size = fs.statSync(file).size;
          queue.push(
            { file, format: "br", weight: size * BROTLI_WEIGHT },
            { file, format: "gz", weight: size },
          );
        }
        queue.sort((a, b) => a.weight - b.weight);
        dispatch();
      })
      .catch(reject);
  }

  try {
    if (builds.length) {
      await promise;
    }
  } finally {
    stopped = true;
    // Don't wait for a failed build's in-flight native compression calls.
    const terminated = Promise.all(
      [...workers].map((worker) => worker.terminate()),
    );
    if (!buildsRemaining && !running) {
      await terminated;
    }
  }
}

if (require.main === module && parentPort) {
  const port = parentPort;
  port.on(
    "message",
    /** @param {CompressionJob} job */ (job) => {
      compressFile(job);
      port.postMessage(null);
    },
  );
}

module.exports = { COMPRESSION_ASSET_TEST, compressAssets };
