const { leaveReactStuck } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

afterAll(() => {
  leaveReactStuck();
});

test("passes before its afterAll hook leaves React stuck", () => {});
