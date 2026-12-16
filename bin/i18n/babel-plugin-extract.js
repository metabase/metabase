const process = require("node:process");

const ttag = require("babel-plugin-ttag").default;

module.exports = function extractTranslations(...args) {
  const plugin = ttag(...args);
  let writeCatalog;

  // ttag accumulates entries across files but serializes the entire catalog in each post hook.
  process.once("beforeExit", (code) => {
    if (code === 0) {
      writeCatalog?.();
    }
  });

  return {
    ...plugin,
    post(file) {
      writeCatalog = () => plugin.post.call(this, file);
    },
  };
};
