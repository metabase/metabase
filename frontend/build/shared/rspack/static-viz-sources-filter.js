const yaml = require("js-yaml");
const { StatsWriterPlugin } = require("webpack-stats-plugin");

const { ROOT_PATH } = require("./static-viz-config");

/**
 * Writes the bundle's source files as a dorny/paths-filter filter, so CI runs the
 * backend static-viz tests when any of them change.
 *
 * @param {object} options
 * @param {string} options.filterName Filter key in the YAML file.
 * @param {string} options.filename   Output path, relative to the repo root.
 */
function createSourcesFilterPlugin({ filterName, filename }) {
  return new StatsWriterPlugin({
    stats: {
      modules: true,
      assets: false,
      nestedModules: false,
      reasons: false,
      excludeModules: [/node_modules/],
    },
    // The bundle output (app/dist) sits four directories below the repo root.
    filename: `../../../../${filename}`,
    transform: (stats) =>
      yaml.dump({
        [filterName]: stats.modules
          .filter(
            (module) =>
              module.type !== "hidden modules" &&
              module.moduleType !== "runtime" &&
              module.nameForCondition != null,
          )
          .map((module) =>
            module.nameForCondition.replace(`${ROOT_PATH}/`, ""),
          ),
      }),
  });
}

module.exports = { createSourcesFilterPlugin };
