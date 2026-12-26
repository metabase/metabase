// @ts-check

/**
 * @this {import("webpack").LoaderContext<Record<string, never>>}
 * @param {string} source
 */
module.exports = function jsonSourceMapLoader(source) {
  /** @type {unknown} */
  const data = JSON.parse(source);
  const json = JSON.stringify(data);
  this.callback(null, `module.exports = JSON.parse(${JSON.stringify(json)});`, {
    version: 3,
    file: this.resourcePath,
    sources: [this.resourcePath],
    sourcesContent: [source],
    names: [],
    mappings: "AAAA",
  });
};
