const crypto = require("crypto");
const fs = require("fs");
const path = require("path");

/** @type {{ convert: (font: Buffer, format: string) => Promise<Buffer> }} */
const fontverter = require("fontverter");

// --- How each face is split -------------------------------------------------

// A page downloads only the chunks it renders. The two sets are disjoint and
// cover everything above the control characters: the second chunk holds only
// what the first leaves out, so a codepoint claimed by both would render tofu
// whenever the browser picked the face that lacks it.
//
// Google's latin subset, widened to whole blocks for the symbols that turn up
// in otherwise-latin text: sub- and superscripts, currency, letterlike, arrows,
// mathematical operators and keyboard symbols. A chart labels a series CO₂, a trend draws an
// arrow, a header carries a summation. None of those is worth fetching an
// entire script for, and a page that renders one while the second chunk is
// still in flight measures the fallback's metrics and lays itself out around
// them. Whole blocks also absorb the singletons Google lists one by one.
//
// Two chunks rather than Google's seven. Measured across Noto Sans, Inter,
// Roboto and PT Sans, a third cost 19-52 kB more for a latin page 28 bytes
// smaller, and folding latin-ext into the first more than doubled it.
/** @type {[number, number][]} */
const LATIN_RANGES = [
  [0x20, 0xff],
  [0x131, 0x131],
  [0x152, 0x153],
  [0x2bb, 0x2bc],
  [0x2c6, 0x2c6],
  [0x2da, 0x2da],
  [0x2dc, 0x2dc],
  [0x2000, 0x20cf],
  [0x2100, 0x214f],
  [0x2190, 0x21ff],
  [0x2200, 0x22ff],
  // The keys a shortcut hint names on a Mac, such as the command key in the
  // search box of every page.
  [0x2300, 0x23ff],
  // zrender sizes every chart's text by measuring this one character on a
  // canvas, and a canvas measurement downloads the chunk that claims the
  // character. No bundled font draws it, so the system font measures it either
  // way. Claimed here, it costs a chart page no script chunk.
  [0x56fd, 0x56fd],
  [0xfeff, 0xfeff],
  [0xfffd, 0xfffd],
];

// A family's OpenType features reach well past what anything here asks for:
// small caps, stylistic sets, swashes. Subsetting keeps every glyph those can
// reach, which is half the glyphs in the richer families. These are the ones a
// browser applies to latin text unasked, plus the numeric set `font-variant-
// numeric` can request, so nothing renders differently for dropping the rest.
const KEPT_FEATURES = [
  "ccmp",
  "liga",
  "clig",
  "calt",
  "rlig",
  "locl",
  "kern",
  "mark",
  "mkmk",
  "rvrn",
  "lnum",
  "onum",
  "pnum",
  "tnum",
  "frac",
  "afrc",
  "ordn",
  "zero",
];

// The subsetter drops the `.notdef` outline by default. That is the box a
// browser draws for a character no font in the stack can render, so without it
// a missing glyph turns into blank space and the text silently loses it.
const SUBSET_OPTIONS = {
  targetFormat: "woff2",
  keepFeatures: KEPT_FEATURES,
  notdefOutline: true,
};

/**
 * Cuts a face down to `characters`, the way the build does.
 * @param {Buffer} buf
 * @param {string} characters
 * @param {typeof SUBSET_OPTIONS} options
 * @returns {Promise<Buffer>}
 */
const subsetFace = async (buf, characters, options = SUBSET_OPTIONS) => {
  /** @type {(font: Buffer, text: string, options: typeof SUBSET_OPTIONS) => Promise<Buffer>} */
  const subsetFont = (await import("subset-font")).default;
  return subsetFont(buf, characters, options);
};

const LAST_CODEPOINT = 0x10ffff;

/** Everything the latin set leaves out, so the two together cover the plane. */
const REST_RANGES = (() => {
  /** @type {[number, number][]} */
  const ranges = [];
  /** @type {number | null} */
  let from = null;
  /** @type {Set<number>} */
  const claimed = new Set();
  for (const [low, high] of LATIN_RANGES) {
    for (let codePoint = low; codePoint <= high; codePoint++) {
      claimed.add(codePoint);
    }
  }
  for (let codePoint = 0x20; codePoint <= LAST_CODEPOINT; codePoint++) {
    const wanted = !claimed.has(codePoint);
    if (wanted && from === null) {
      from = codePoint;
    } else if (!wanted && from !== null) {
      ranges.push([from, codePoint - 1]);
      from = null;
    }
  }
  if (from !== null) {
    ranges.push([from, LAST_CODEPOINT]);
  }
  return ranges;
})();

/** @param {number} codePoint */
const hex = (codePoint) => codePoint.toString(16).toUpperCase();

// CSS writes `U+` once at the start of a range and never on its end, so a range
// reads `U+20-FF`. A browser drops a `unicode-range` it cannot parse, and the
// face then matches every codepoint, which makes every page fetch every chunk
// of the family it uses.
/** @param {[number, number][]} ranges */
const unicodeRange = (ranges) =>
  ranges
    .map(([from, to]) =>
      from === to ? `U+${hex(from)}` : `U+${hex(from)}-${hex(to)}`,
    )
    .join(", ");

/**
 * Every codepoint in the ranges, as a string for the subsetter.
 * @param {[number, number][]} ranges
 */
const characters = (ranges) => {
  let out = "";
  for (const [from, to] of ranges) {
    for (let codePoint = from; codePoint <= to; codePoint++) {
      // Surrogates are not characters and throw when built into a string.
      if (codePoint >= 0xd800 && codePoint <= 0xdfff) {
        continue;
      }
      out += String.fromCodePoint(codePoint);
    }
  }
  return out;
};

// The rest set spans a million codepoints and every face asks for it.
/** @type {string | undefined} */
let latin;
/** @type {string | undefined} */
let rest;
const latinCharacters = () => (latin ??= characters(LATIN_RANGES));
const restCharacters = () => (rest ??= characters(REST_RANGES));

// --- What a font says about itself ------------------------------------------

// `local()` matches a font by its full name or its PostScript name.
const FULL_NAME = 4;
const POSTSCRIPT_NAME = 6;

const WINDOWS_PLATFORM = 3;

/**
 * @param {Buffer} sfnt
 * @param {string} tag
 */
const tableOffset = (sfnt, tag) => {
  const count = sfnt.readUInt16BE(4);
  for (let i = 0; i < count; i++) {
    const record = 12 + i * 16;
    if (sfnt.toString("latin1", record, record + 4) === tag) {
      return sfnt.readUInt32BE(record + 8);
    }
  }
  return null;
};

/** @param {Buffer} sfnt */
const readNames = (sfnt) => {
  /** @type {Partial<Record<number, string>>} */
  const names = {};
  const offset = tableOffset(sfnt, "name");
  if (offset === null) {
    return names;
  }
  const table = sfnt.subarray(offset);
  const count = table.readUInt16BE(2);
  const storage = table.readUInt16BE(4);
  for (let i = 0; i < count; i++) {
    const record = 6 + i * 12;
    // A Macintosh record may hold UTF-16 while declaring a single-byte
    // encoding, which decodes to nonsense.
    if (table.readUInt16BE(record) !== WINDOWS_PLATFORM) {
      continue;
    }
    const nameId = table.readUInt16BE(record + 6);
    const length = table.readUInt16BE(record + 8);
    const from = storage + table.readUInt16BE(record + 10);
    names[nameId] = Buffer.from(table.subarray(from, from + length))
      .swap16()
      .toString("utf16le");
  }
  return names;
};

/**
 * The weight a face was drawn at, and the names a browser matches an installed
 * copy against.
 *
 * @param {Buffer} font a woff2, woff or sfnt file
 */
const readFontMetadata = async (font) => {
  const sfnt = await fontverter.convert(font, "truetype");
  const names = readNames(sfnt);
  return {
    weight: sfnt.readUInt16BE((tableOffset(sfnt, "OS/2") ?? 0) + 4),
    localNames: [names[FULL_NAME] ?? "", names[POSTSCRIPT_NAME] ?? ""].filter(
      Boolean,
    ),
  };
};

// --- The @font-face rules ---------------------------------------------------

// The browser takes the first it understands.
const FORMATS = { woff2: "woff2", woff: "woff", ttf: "truetype" };

// The default family is the one a stock instance loads, so it keeps a `woff`
// and a `ttf` beside its `woff2`. Both are cut from the same chunk, so they
// cover exactly what the `woff2` covers. Every other family declares only the
// format its source is in.
/** @type {(keyof typeof FORMATS)[]} */
const FALLBACK_FORMATS = ["woff", "ttf"];

// The default font is on the critical path of every page, so `swap` there
// would flash a fallback on each load.
const DEFAULT_FAMILY = "Lato";

/**
 * The extra container formats a family's chunks are also written in.
 * @param {string} directory
 */
const fallbackFormatsFor = (directory) =>
  directory.replace(/_/g, " ") === DEFAULT_FAMILY ? FALLBACK_FORMATS : [];

/**
 * Re-wraps a chunk in another container format, leaving the glyphs alone.
 * @param {Buffer} chunk
 * @param {string} extension
 * @returns {Promise<Buffer>}
 */
const convertFace = (chunk, extension) =>
  fontverter.convert(chunk, extension === "ttf" ? "truetype" : extension);

/** @param {string} family */
const quoted = (family) => (family.includes(" ") ? `"${family}"` : family);

/** @param {{ directory: string, family: string, stem: string, weight: number, localNames: string[] }} metadata */
const face = ({ directory, family, stem, weight, localNames }) =>
  [
    "@font-face {",
    `  font-family: ${quoted(family)};`,
    "  font-style: normal;",
    `  font-weight: ${weight};`,
    family === DEFAULT_FAMILY ? null : "  font-display: swap;",
    "  src:",
    [
      ...localNames.map((name) => `    local("${name}")`),
      `    url("~fonts/${directory}/${stem}.woff2") format("woff2")`,
    ].join(",\n") + ";",
    "}",
  ]
    .filter((line) => line !== null)
    .join("\n");

/** @param {string} fontsDir */
const familiesIn = (fontsDir) =>
  fs
    .readdirSync(fontsDir, { withFileTypes: true })
    .filter((entry) => entry.isDirectory())
    .map((entry) => entry.name)
    .sort((a, b) =>
      a.replace(/_/g, " ") === DEFAULT_FAMILY
        ? -1
        : b.replace(/_/g, " ") === DEFAULT_FAMILY
          ? 1
          : a.localeCompare(b),
    );

/**
 * The bundled `@font-face` rules, read out of the fonts, so the stylesheet
 * cannot drift from the files it describes.
 *
 * @param {string} fontsDir
 * @param {(file: string) => void} onRead called with every file consulted
 */
const buildFontFaces = async (fontsDir, onRead) => {
  /** @type {string[]} */
  const blocks = [];
  for (const file of bundledFontFiles(fontsDir)) {
    const directory = path.dirname(file);
    const family = directory.replace(/_/g, " ");
    const stem = path.basename(file, ".woff2");
    const source = path.join(fontsDir, file);
    onRead(source);
    const { weight, localNames } = await readFontMetadata(
      fs.readFileSync(source),
    );
    blocks.push(face({ directory, family, stem, weight, localNames }));
  }
  return blocks.join("\n\n") + "\n";
};

/** @param {string} fontsDir */
const bundledFontFiles = (fontsDir) =>
  familiesIn(fontsDir).flatMap((directory) =>
    fs
      .readdirSync(path.join(fontsDir, directory))
      .filter((file) => file.endsWith(".woff2"))
      .sort()
      .map((file) => path.join(directory, file)),
  );

const LATIN_UNICODE_RANGE = unicodeRange(LATIN_RANGES);
const REST_UNICODE_RANGE = unicodeRange(REST_RANGES);
/** @type {readonly ["latin", "rest"]} */
const CHUNK_NAMES = ["latin", "rest"];

// Hash the subsetter itself so patched and unpatched copies use different keys.
const RECIPE = crypto
  .createHash("sha1")
  .update(
    JSON.stringify([
      FORMATS,
      LATIN_UNICODE_RANGE,
      REST_UNICODE_RANGE,
      SUBSET_OPTIONS,
    ]),
  )
  .update(fs.readFileSync(require.resolve("subset-font")))
  .digest("hex");

/**
 * @param {string} file
 * @param {Buffer} font
 */
function fontChunkPaths(file, font) {
  const key = crypto
    .createHash("sha1")
    .update(font)
    .update(RECIPE)
    .digest("hex")
    .slice(0, 12);
  const stem = file.slice(0, -".woff2".length);
  return CHUNK_NAMES.map((name) => ({
    name,
    relativePath: `${stem}.${key}.${name}.woff2`,
  }));
}

/**
 * @param {Buffer} font
 * @param {(typeof CHUNK_NAMES)[number]} name
 * @param {string} directory
 */
async function generateFontChunk(font, name, directory) {
  const text = name === "latin" ? latinCharacters() : restCharacters();
  const subset = await subsetFace(font, text);
  /** @type {{extension: string, contents: Buffer}[]} */
  const files = [];
  for (const extension of fallbackFormatsFor(directory)) {
    files.push({ extension, contents: await convertFace(subset, extension) });
  }
  return [...files, { extension: "woff2", contents: subset }];
}

/**
 * @param {string} chunkPath
 * @param {{extension: string, contents: Uint8Array}[]} files
 */
function writeFontChunk(chunkPath, files) {
  fs.mkdirSync(path.dirname(chunkPath), { recursive: true });
  // The woff2 is the cache marker, so publish it after the fallback formats.
  for (const { extension, contents } of files) {
    const target = chunkPath.replace(/woff2$/, extension);
    const tmp = `${target}.${process.pid}.${Math.random().toString(36).slice(2)}.tmp`;
    fs.writeFileSync(tmp, contents);
    fs.renameSync(tmp, target);
  }
}

// --- Where the emitted files land -------------------------------------------

/**
 * Output path for a bundled font, under `prefix`.
 *
 * The family directory stays, because the backend derives the whitelabel font
 * list from those names. The loader's cache key does not: the content hash
 * below already tells two versions apart.
 *
 * The latin chunk takes the name the whole face would have had, so anything
 * looking a face up outside the stylesheet finds it, and only the second chunk
 * is marked.
 *
 * @param {{ filename: string }} pathData
 * @param {string} prefix
 */
const fontAssetName = (pathData, prefix) => {
  // e.g. frontend/fonts/PT_Serif/PTSerif-Bold.woff2 -> PT_Serif
  const segments = pathData.filename.split("/");
  const family = segments[segments.length - 2];
  const name = segments[segments.length - 1]
    .replace(/\.[^.]+$/, "")
    .replace(/\.[a-f0-9]{12}\.latin$/, "")
    .replace(/\.[a-f0-9]{12}(?=\.rest$)/, "");
  return `${prefix}/${family}/${name}.[contenthash:8][ext]`;
};

// --- Wiring every bundler needs ---------------------------------------------

const ROOT = path.resolve(__dirname, "../../../..");
const FONT_SUBSET_OPTIONS = {
  fontsDir: path.join(ROOT, "frontend/fonts"),
  outputDir: path.join(ROOT, "node_modules/.cache/font-subsets"),
};

/**
 * Where `import "fonts.css"` lands. No such file exists: the loader below supplies every rule, so
 * the stylesheet cannot drift from the fonts it describes.
 */
const FONT_FACES_VIRTUAL_MODULE = {
  [path.join(ROOT, "frontend/fonts/fonts.css")]:
    "/* built by the font-subset loader */\n",
};

/**
 * Fills in that module. A `pre` loader, so css-loader sees the rules and resolves their `url()`
 * against the chunks this writes.
 *
 * @param {{ unicodeRangesAsset?: string }} [loaderOptions] `unicodeRangesAsset` is the output path
 *   to publish the chunk ranges at, for the one build whose output the backend reads
 * @returns {{
 *   test: RegExp,
 *   enforce: "pre",
 *   use: { loader: string, options: { fontsDir: string, outputDir: string } }[],
 * }}
 */
const fontFacesRule = (loaderOptions = {}) => ({
  test: /[\\/]frontend[\\/]fonts[\\/]fonts\.css$/,
  enforce: "pre",
  use: [
    {
      loader: require.resolve("./loaders/font-subset-loader"),
      options: {
        ...FONT_SUBSET_OPTIONS,
        ...loaderOptions,
      },
    },
  ],
});

const FONT_FACES_RULE = fontFacesRule();

module.exports = {
  FONT_FACES_RULE,
  FORMATS,
  FONT_FACES_VIRTUAL_MODULE,
  FONT_SUBSET_OPTIONS,
  LATIN_UNICODE_RANGE,
  REST_UNICODE_RANGE,
  SUBSET_OPTIONS,
  fontFacesRule,
  latinCharacters,
  restCharacters,
  subsetFace,
  buildFontFaces,
  bundledFontFiles,
  fontChunkPaths,
  generateFontChunk,
  writeFontChunk,
  fallbackFormatsFor,
  fontAssetName,
};
