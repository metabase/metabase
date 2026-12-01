const {
  createStaticVizConfig,
} = require("./frontend/build/shared/rspack/static-viz-config");
const {
  createSourcesFilterPlugin,
} = require("./frontend/build/shared/rspack/static-viz-sources-filter");

const MAX_ASSET_SIZE = 3.5 * 1024 * 1024;

module.exports = () =>
  createStaticVizConfig({
    entryName: "lib-static-viz",
    entryImport: "./app-static-viz.ts",
    maxAssetSize: MAX_ASSET_SIZE,
    plugins: [
      createSourcesFilterPlugin({
        filterName: "static_viz",
        filename: ".github/static-viz-sources.yaml",
      }),
    ],
  });
