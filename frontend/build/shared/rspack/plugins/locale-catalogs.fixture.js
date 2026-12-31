// @ts-check

const fs = require("node:fs");
const path = require("node:path");

const { rspack } = require("@rspack/core");

const { LocaleCatalogs } = require("./locale-catalogs");

const [root, target, publicPath, watchAction] = process.argv.slice(2);
const emit = target === "app";
const localesDir = path.join(root, "locales");

// Count locale reads to prove unrelated watch rebuilds reuse the cached snapshot.
let localeReads = 0;
if (watchAction === "unrelated-edit") {
  const realReadFileSync = fs.readFileSync;
  // @ts-expect-error -- Spy wrapper preserves all readFileSync overloads at runtime.
  fs.readFileSync = function countingReadFileSync(filePath, ...rest) {
    if (
      typeof filePath === "string" &&
      filePath.startsWith(localesDir + path.sep)
    ) {
      localeReads++;
    }
    return realReadFileSync.call(fs, filePath, ...rest);
  };
}

const compiler = rspack({
  context: root,
  resolve: { extensions: [".js", ".ts"] },
  entry: "./index.js",
  mode: "production",
  devtool: "source-map",
  output: {
    path: path.join(root, "dist"),
    publicPath,
    clean: true,
    library: { type: "commonjs2" },
  },
  module: {
    rules: [
      {
        test: /\.ts$/,
        loader: "builtin:swc-loader",
        options: { jsc: { parser: { syntax: "typescript" } } },
      },
    ],
  },
  plugins: [
    new LocaleCatalogs({
      localesDir,
      emit,
      basePrefix: emit ? "" : "../dist/",
    }),
  ],
});

/** @type {string[] | undefined} */
let initialScripts;
let buildCount = 0;

/** @param {Error | null} error @param {import('@rspack/core').Stats} [stats] */
function onBuild(error, stats) {
  if (error || !stats || stats.hasErrors()) {
    compiler.close(() => {
      console.error(error ?? stats?.toString({ all: false, errors: true }));
      process.exitCode = 1;
    });
    return;
  }

  buildCount++;
  const { compilation } = stats;
  const scripts = compilation
    .getAssets()
    .filter(({ name }) => /^locale-.*\.js$/.test(name))
    .map(({ name, info }) => ({
      name,
      immutable: info.immutable,
      minimized: info.minimized,
    }));
  const scriptNames = scripts.map(({ name }) => name).sort();

  if (watchAction) {
    if (!initialScripts) {
      initialScripts = scriptNames;
      // Let Rspack install its watchers before triggering the change.
      setTimeout(() => {
        if (watchAction === "edit-and-add") {
          fs.writeFileSync(
            path.join(localesDir, "de.json"),
            JSON.stringify({ headers: { language: "de" }, text: "changed" }),
          );
          fs.writeFileSync(
            path.join(localesDir, "fr.json"),
            JSON.stringify({ headers: { language: "fr" }, text: "bonjour" }),
          );
        } else if (watchAction === "unrelated-edit") {
          fs.appendFileSync(
            path.join(root, "index.js"),
            "\nexport const x = 1;\n",
          );
        }
      }, 100);
      return;
    }

    if (
      watchAction === "edit-and-add" &&
      (scriptNames.length < 2 || scriptNames.includes(initialScripts[0]))
    ) {
      return;
    }
    if (watchAction === "unrelated-edit" && buildCount < 2) {
      return;
    }
  }

  const tracksLocales = compilation.contextDependencies.has(localesDir);
  const tracksMissing = compilation.missingDependencies.has(localesDir);
  compiler.close((closeError) => {
    if (closeError) {
      console.error(closeError);
      process.exitCode = 1;
    } else {
      process.stdout.write(
        JSON.stringify({
          tracksLocales,
          tracksMissing,
          scripts,
          initialScripts,
          localeReads,
          buildCount,
        }),
      );
    }
  });
}

if (watchAction) {
  compiler.watch({}, onBuild);
} else {
  compiler.run(onBuild);
}
