const { leaveReactStuck } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

test("passes after it leaves React stuck", () => {
  expect(() => leaveReactStuck()).toThrow();
});
