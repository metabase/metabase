const { WEBPACK_BUNDLE } = require("../constants");

module.exports.SWC_LOADER = {
  loader: "builtin:swc-loader",
  options: {
    jsc: {
      loose: true,
      transform: {
        react: {
          runtime: "automatic",
          refresh: WEBPACK_BUNDLE === "hot",
        },
      },
      parser: {
        syntax: "typescript",
        tsx: true,
      },
      experimental: {
        plugins: [
          // Instrumentation slows builds significantly and should only run in the nightly coverage CI job.
          ...(process.env.INSTRUMENT_COVERAGE === "true"
            ? [["swc-plugin-coverage-instrument", {}]]
            : []),
        ],
      },
    },

    sourceMaps: true,
    minify: false, // produces same bundle size, but cuts 1s locally
    env: {},
  },
};
