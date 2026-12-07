// Runs the spec files in the order of HARNESS_COMPAT_ORDER, a JSON list of
// their paths, instead of jest's order, which depends on earlier runs. A path
// can be relative to the working directory. Files that are not in the list
// run after the others.
const { createRequire } = require("node:module");
const path = require("node:path");

const requireFromJest = createRequire(require.resolve("jest"));
const Sequencer = requireFromJest("@jest/test-sequencer").default;

module.exports = class GivenOrderSequencer extends Sequencer {
  sort(tests) {
    const order = JSON.parse(process.env.HARNESS_COMPAT_ORDER ?? "[]").map(
      (file) => path.resolve(file),
    );
    const positionOf = (test) => {
      const position = order.indexOf(test.path);
      return position === -1 ? order.length : position;
    };
    return [...tests].sort((a, b) => positionOf(a) - positionOf(b));
  }
};
