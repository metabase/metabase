const { leaveReactStuck } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

leaveReactStuck();

test("never runs, because the file does not load", () => {});
