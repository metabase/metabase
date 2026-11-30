// @ts-check
const {
  createStaticVizConfig,
} = require("./frontend/build/shared/rspack/static-viz-config");
const {
  createSourcesFilterPlugin,
} = require("./frontend/build/shared/rspack/static-viz-sources-filter");

const BUNDLE_NAME = "lib-static-viz-custom";

// Budget with ~10% headroom so a leaked dependency fails the build instead
const MAX_ASSET_SIZE = 2.2 * 1024 * 1024;

module.exports = () =>
  createStaticVizConfig({
    entryName: BUNDLE_NAME,
    entryImport: "./app-static-viz-custom.ts",
    maxAssetSize: MAX_ASSET_SIZE,
    plugins: [
      createSourcesFilterPlugin({
        filterName: "static_viz_custom",
        filename: ".github/static-viz-custom-sources.yaml",
      }),
    ],
  });
