// @ts-check

const { rspack, CssExtractRspackPlugin } = require("@rspack/core");

const mainConfig = require("../../../../rspack.main.config.js");

const [, , rootDir, distDir, edition] = process.argv;

const splitChunks = mainConfig.optimization?.splitChunks;
if (!splitChunks) {
  throw new Error(
    "Expected rspack.main.config.js to define optimization.splitChunks",
  );
}

const entry = {
  "app-main": "./src/app-main.js",
  "app-public": "./src/app-public.js",
  "app-embed": "./src/app-embed.js",
  "app-embed-sdk": "./src/app-embed-sdk.js",
  "app-embed-mcp": "./src/app-embed-mcp.js",
  styles: "./src/styles-entry.js",
  ...(edition === "ee" && {
    "app-data-app": "./src/app-data-app.js",
    "data-app-vendors": "./src/data-app-vendors.js",
  }),
};

const compiler = rspack({
  mode: "production",
  context: rootDir,
  entry,
  output: {
    path: distDir,
    filename: "[name].[contenthash].js",
    clean: true,
  },
  module: {
    rules: [
      {
        test: /\.css$/,
        use: [CssExtractRspackPlugin.loader, require.resolve("css-loader")],
        type: "javascript/auto",
      },
    ],
  },
  optimization: {
    runtimeChunk: "single",
    splitChunks,
    minimize: false,
  },
  plugins: [
    new CssExtractRspackPlugin({
      filename: "[name].[contenthash].css",
      chunkFilename: "[id].[contenthash].css",
    }),
  ],
});

compiler.run((err, stats) => {
  if (err) {
    console.error(err);
    process.exit(1);
  }
  if (!stats || stats.hasErrors()) {
    console.error(stats ? stats.toString({ errors: true }) : "Missing stats");
    process.exit(1);
  }
  const json = stats.toJson({ all: false, entrypoints: true });
  compiler.close((closeErr) => {
    if (closeErr) {
      console.error(closeErr);
      process.exit(1);
    }
    process.stdout.write(JSON.stringify(json));
  });
});
