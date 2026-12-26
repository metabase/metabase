const fs = require("fs");
const path = require("path");
const workerThreads = require("worker_threads");
const { Worker, parentPort } = workerThreads;

const {
  bundledFontFiles,
  fontChunkPaths,
  generateFontChunk,
  writeFontChunk,
} = require("./fonts");

/** @typedef {{source: string, directory: string, chunks: {name: Parameters<typeof generateFontChunk>[1], target: string}[]}} FontJob */
/** @typedef {{target: string, files: Parameters<typeof writeFontChunk>[1]}} FontChunk */

/** @param {{fontsDir: string, outputDir: string, maxThreads: number}} options */
async function prewarmFontSubsets({ fontsDir, outputDir, maxThreads }) {
  const jobs = bundledFontFiles(fontsDir).flatMap((file) => {
    const source = path.join(fontsDir, file);
    const chunks = fontChunkPaths(file, fs.readFileSync(source))
      .map(({ name, relativePath }) => ({
        name,
        target: path.join(outputDir, relativePath),
      }))
      .filter(({ target }) => !fs.existsSync(target));
    return chunks.length
      ? [{ source, directory: path.dirname(file), chunks }]
      : [];
  });
  const workerCount = Math.min(maxThreads, jobs.length);
  /** @type {FontJob[][]} */
  const batches = Array.from({ length: workerCount }, () => []);
  jobs.forEach((job, index) => batches[index % workerCount].push(job));

  /** @type {Set<Worker>} */
  const workers = new Set();
  try {
    await Promise.all(
      batches.map(
        /** @returns {Promise<void>} */ (batch) =>
          new Promise((resolve, reject) => {
            const worker = new Worker(__filename, { workerData: batch });
            workers.add(worker);
            worker.on(
              "message",
              /** @param {FontChunk} chunk */ (chunk) => {
                try {
                  writeFontChunk(chunk.target, chunk.files);
                } catch (error) {
                  reject(error);
                }
              },
            );
            worker.once("error", reject);
            worker.once("exit", (code) => {
              workers.delete(worker);
              if (code === 0) {
                resolve();
              } else {
                reject(
                  new Error(`Font subset worker exited with code ${code}`),
                );
              }
            });
          }),
      ),
    );
  } finally {
    await Promise.all([...workers].map((worker) => worker.terminate()));
  }
}

/**
 * @param {FontJob[]} batch
 * @param {import('worker_threads').MessagePort} port
 */
async function generateBatch(batch, port) {
  for (const { source, directory, chunks } of batch) {
    const font = fs.readFileSync(source);
    for (const { name, target } of chunks) {
      const files = await generateFontChunk(font, name, directory);
      /** @type {FontChunk} */
      const chunk = { target, files };
      port.postMessage(chunk);
    }
  }
}

if (require.main === module && parentPort) {
  /** @type {FontJob[]} */
  const batch = workerThreads.workerData;
  generateBatch(batch, parentPort);
}

module.exports = { prewarmFontSubsets };
