// A package with "type": "module" in its root manifest can have a CommonJS
// build in a folder whose own manifest has "type": "commonjs". Node and jest
// use the nearest manifest, so they load that build as CommonJS.
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

let root;

beforeAll(() => {
  root = fs.mkdtempSync(path.join(os.tmpdir(), "harness-compat-"));
});

afterAll(() => {
  fs.rmSync(root, { recursive: true, force: true });
});

const writeFile = (file, content) => {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, content);
};

test("require() loads the CommonJS build of a package whose root type is module", () => {
  const packageDir = path.join(root, "node_modules", "dual-format");
  writeFile(
    path.join(packageDir, "package.json"),
    JSON.stringify({ name: "dual-format", type: "module" }),
  );
  writeFile(
    path.join(packageDir, "dist/commonjs/package.json"),
    JSON.stringify({ type: "commonjs" }),
  );
  writeFile(
    path.join(packageDir, "dist/commonjs/index.js"),
    'exports.format = "commonjs";',
  );

  const build = require(path.join(packageDir, "dist/commonjs/index.js"));

  expect(build.format).toBe("commonjs");
});
