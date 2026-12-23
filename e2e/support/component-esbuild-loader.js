const path = require("path");

const esbuild = require("esbuild");

const LOADER_BY_EXT = {
  ".ts": "ts",
  ".tsx": "tsx",
  ".js": "jsx",
  ".jsx": "jsx",
};

// Replaces babel-loader for Cypress component specs: no custom Babel plugins are
// needed here, and esbuild runs asynchronously across cores in native code.
module.exports = function componentEsbuildLoader(source) {
  const callback = this.async();
  const ext = path.extname(this.resourcePath).toLowerCase();
  const loader = LOADER_BY_EXT[ext] ?? "js";

  esbuild
    .transform(source, {
      loader,
      target: "chrome130",
      jsx: "transform",
      sourcefile: this.resourcePath,
    })
    .then(
      (result) => callback(null, result.code, result.map || undefined),
      (error) => callback(error),
    );
};
