// Rspack 2.3 no longer maps native JSON modules. Keep maps for the
// standalone locale and emoji chunks by giving them a JS source.
/** @type {import("@rspack/core").RuleSetRule} */
const JSON_SOURCE_MAP_RULE = {
  test: /[\\/](?:app[\\/]locales[\\/][^\\/]+|EmojiPicker[\\/]emojibase[\\/]en)\.json$/,
  type: "javascript/auto",
  loader: require.resolve("./loaders/json-source-map-loader"),
};

module.exports = { JSON_SOURCE_MAP_RULE };
