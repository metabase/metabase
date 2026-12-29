// @ts-check
// Bundles bin/custom-expression-compiler into one file that plain `node` runs outside of the checkout.
// The evals use it to compile generated formulas with the app's own code.
const path = require("path");

const {
  RESOLVE_ALIASES,
} = require("./frontend/build/shared/rspack/resolve-aliases");
const {
  SIDE_EFFECT_FREE_RULE,
} = require("./frontend/build/shared/rspack/side-effect-free-modules");

/** @type {import('@rspack/cli').Configuration} */
module.exports = {
  mode: "production",
  context: __dirname,
  entry: "./bin/custom-expression-compiler/index.ts",
  target: "node",
  devtool: false,
  output: {
    path: path.join(__dirname, "target"),
    // .cjs, so that it also runs from a directory whose package.json has `"type": "module"`
    filename: "custom-expression-compiler.cjs",
    // one file, also with dynamic imports
    asyncChunks: false,
  },
  resolve: {
    extensions: [".ts", ".tsx", ".js"],
    alias: RESOLVE_ALIASES,
  },
  module: {
    rules: [
      SIDE_EFFECT_FREE_RULE,
      {
        test: /\.(tsx?|js)$/,
        exclude: [/node_modules/, RESOLVE_ALIASES.cljs],
        use: [{ loader: "babel-loader", options: { cacheDirectory: false } }],
      },
    ],
  },
  // stack traces stay readable, and nobody downloads this
  optimization: { minimize: false },
};
