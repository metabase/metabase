const { setImmediate } = require("node:timers");

const { leaveReactStuckQuietly } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

test("passes, and later a render leaves React stuck", () => {
  setImmediate(leaveReactStuckQuietly);
});
