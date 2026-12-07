const { setImmediate } = require("node:timers");

const { leaveReactStuck } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

test("passes, and later a render leaves React stuck", () => {
  setImmediate(() => {
    try {
      leaveReactStuck();
    } catch {
      // Only the state that React is left in matters.
    }
  });
});
