const fs = require("fs");
const path = require("path");

const {
  FORMATS,
  LATIN_UNICODE_RANGE,
  REST_UNICODE_RANGE,
  buildFontFaces,
  fallbackFormatsFor,
  fontChunkPaths,
  generateFontChunk,
  writeFontChunk,
} = require("../fonts");

/** @type {Map<string, Promise<void>>} */
const pendingChunks = new Map();

/**
 * @typedef {{
 *   async: () => (error: Error | null, result?: string) => void,
 *   getOptions: () => {fontsDir: string, outputDir: string, unicodeRangesAsset?: string},
 *   emitFile: (file: string, content: string) => void,
 *   addDependency: (file: string) => void,
 *   addContextDependency: (directory: string) => void,
 * }} FontLoaderContext
 */

/**
 * Builds the bundled `@font-face` rules, then splits each face into a latin
 * chunk and a chunk holding everything else, declared with a `unicode-range`.
 * Coverage is unchanged: the browser fetches the second chunk on demand.
 *
 * The whole stylesheet is this loader's return value, and its resource is a
 * virtual module. Subsetting a face costs around 100ms, so chunks are cached on
 * disk: a cold build pays about eighteen seconds, later builds nothing.
 * @this {FontLoaderContext}
 */
module.exports = function fontSubsetLoader() {
  const callback = this.async();
  rewrite(this).then((rewritten) => callback(null, rewritten), callback);
};

/** @param {FontLoaderContext} loader */
async function rewrite(loader) {
  const { fontsDir, outputDir, unicodeRangesAsset } = loader.getOptions();
  fs.mkdirSync(outputDir, { recursive: true });
  // A rule written outside this stylesheet has to declare every chunk of a face
  // with its range. The keys are the chunk names in the emitted filenames.
  if (unicodeRangesAsset) {
    loader.emitFile(
      unicodeRangesAsset,
      JSON.stringify({
        latin: LATIN_UNICODE_RANGE,
        rest: REST_UNICODE_RANGE,
      }),
    );
  }
  // Nothing here comes from the module's own resource, so everything it is
  // built from has to invalidate it explicitly.
  loader.addDependency(require.resolve("../fonts"));
  loader.addContextDependency(fontsDir);
  const css = await buildFontFaces(fontsDir, (file) =>
    loader.addDependency(file),
  );

  /** @param {string} rel */
  const chunksFor = async (rel) => {
    const source = path.join(fontsDir, rel);
    loader.addDependency(source);
    const buf = fs.readFileSync(source);
    const made = { latin: "", rest: "" };
    for (const { name, relativePath } of fontChunkPaths(rel, buf)) {
      const chunkPath = path.resolve(outputDir, relativePath);
      if (!fs.existsSync(chunkPath)) {
        let pending = pendingChunks.get(chunkPath);
        if (!pending) {
          pending = generateFontChunk(buf, name, path.dirname(rel))
            .then((files) => writeFontChunk(chunkPath, files))
            .finally(() => pendingChunks.delete(chunkPath));
          pendingChunks.set(chunkPath, pending);
        }
        await pending;
      }
      made[name] = relativePath;
    }
    return made;
  };

  /** @param {string} chunkRel */
  const sourcesFor = (chunkRel) => {
    /** @type {(keyof typeof FORMATS)[]} */
    const extensions = ["woff2", ...fallbackFormatsFor(path.dirname(chunkRel))];
    return extensions
      .map(
        (extension) =>
          `url("~generated-fonts/${chunkRel.replace(/woff2$/, extension)}") format("${FORMATS[extension]}")`,
      )
      .join(",\n    ");
  };

  /** @param {string} block */
  const splitFace = async (block) => {
    const urls = [
      ...block.matchAll(/url\("~fonts\/([^"]+\.woff2)"\) format\("woff2"\)/g),
    ];
    // Every bundled face names exactly one woff2. Anything else is not ours
    // to cut, so it passes through.
    if (urls.length !== 1) {
      return block;
    }
    const rel = urls[0][1];
    if (!fs.existsSync(path.join(fontsDir, rel))) {
      return block;
    }

    const { latin, rest } = await chunksFor(rel);

    /**
     * @param {string} face
     * @param {string} chunkRel
     * @param {string} range
     */
    const withChunk = (face, chunkRel, range) =>
      face
        .replace(urls[0][0], sourcesFor(chunkRel))
        .replace(/\}$/, `  unicode-range: ${range};\n}`);

    return (
      withChunk(block, latin, LATIN_UNICODE_RANGE) +
      "\n\n" +
      withChunk(swapped(block), rest, REST_UNICODE_RANGE)
    );
  };

  /** @type {string[]} */
  const out = [];
  let cursor = 0;
  /** @type {RegExpExecArray | null} */
  let block;
  const blockRe = /@font-face \{[^}]*\}/g;
  while ((block = blockRe.exec(css)) !== null) {
    out.push(css.slice(cursor, block.index));
    cursor = block.index + block[0].length;
    out.push(await splitFace(block[0]));
  }
  out.push(css.slice(cursor));
  return out.join("");
}

/**
 * The second chunk is never on the critical path, so it always swaps. Without
 * this the default family would hide the characters in it while it downloads,
 * where the system font used to draw them at once.
 * @param {string} face
 */
function swapped(face) {
  return face.includes("font-display:")
    ? face
    : face.replace(/\}$/, "  font-display: swap;\n}");
}
