import { execFileSync } from "child_process";
import fs from "fs";
import os from "os";
import path from "path";

it.each([
  ["production", "false"],
  ["development", "true"],
])(
  "only loads SDK JavaScript source maps in development (%s)",
  (mode, expected) => {
    const hasSourceMapLoader = execFileSync(
      process.execPath,
      [
        "-e",
        `const { module: { rules } } = require('./rspack.embedding-sdk-bundle.config');
       process.stdout.write(String(rules.some(rule => rule.use?.includes('source-map-loader'))));`,
      ],
      {
        cwd: path.resolve(__dirname, "../../../.."),
        env: { ...process.env, WEBPACK_BUNDLE: mode, COMPRESSION: "false" },
        encoding: "utf8",
      },
    );
    expect(hasSourceMapLoader).toBe(expected);
  },
);

it.each([
  ["main", "production"],
  ["embedding-sdk-bundle", "development"],
])(
  "emits lazy JSON source maps in the %s %s build without changing their data",
  (config, mode) => {
    const context = fs.mkdtempSync(path.join(os.tmpdir(), "json-source-maps-"));
    const output = path.join(context, "dist");
    const inputs = {
      "locale-fr-json": "resources/frontend_client/app/locales/fr.json",
      "emoji-data":
        "frontend/src/metabase/common/components/EmojiPicker/emojibase/en.json",
    };
    const json = '{\n  "label": "L’été 😀", "entries": ["\\n", "\\\""]\n}\n';

    try {
      for (const file of Object.values(inputs)) {
        const source = path.join(context, file);
        fs.mkdirSync(path.dirname(source), { recursive: true });
        fs.writeFileSync(source, json);
      }
      const imports = Object.entries(inputs).map(
        ([chunk, file]) =>
          `import(/* webpackChunkName: "${chunk}" */ "./${file}").then(m => m.default)`,
      );
      fs.writeFileSync(
        path.join(context, "index.js"),
        `module.exports = Promise.all([${imports.join(",")}]);`,
      );

      // Run the native compiler in Node rather than Jest's module resolver.
      execFileSync(
        process.execPath,
        [
          "-e",
          `
          const { rspack } = require('@rspack/core');
          const { devtool, mode, module } = require(process.argv[3]);
          rspack({
            context: process.argv[1],
            mode,
            devtool,
            target: 'node',
            output: { path: process.argv[2], library: { type: 'commonjs2' } },
            entry: './index.js',
            resolveLoader: { modules: [require('path').resolve('node_modules')] },
            module,
          }, (error, stats) => {
            if (error) { throw error; }
            if (stats.hasErrors()) { throw new Error(stats.toString('errors-only')); }
          });
        `,
          context,
          output,
          `./rspack.${config}.config`,
        ],
        {
          cwd: path.resolve(__dirname, "../../../.."),
          env: { ...process.env, WEBPACK_BUNDLE: mode, COMPRESSION: "false" },
        },
      );

      for (const [chunk, file] of Object.entries(inputs)) {
        const name = `${chunk}.js`;
        const script = fs.readFileSync(path.join(output, name), "utf8");
        expect(script).toContain(`//# sourceMappingURL=${name}.map`);
        const map: unknown = JSON.parse(
          fs.readFileSync(path.join(output, `${name}.map`), "utf8"),
        );
        expect(map).toMatchObject({
          file: name,
          sources: [expect.stringContaining(file)],
          sourcesContent: [json],
          mappings: expect.stringMatching(/[A-Za-z]/),
        });
      }
      const loaded: unknown = JSON.parse(
        execFileSync(
          process.execPath,
          [
            "-e",
            "require(process.argv[1]).then(data => console.log(JSON.stringify(data)))",
            path.join(output, "main.js"),
          ],
          { encoding: "utf8" },
        ),
      );
      expect(loaded).toEqual([
        { label: "L’été 😀", entries: ["\n", '"'] },
        { label: "L’été 😀", entries: ["\n", '"'] },
      ]);
    } finally {
      fs.rmSync(context, { recursive: true, force: true });
    }
  },
);
