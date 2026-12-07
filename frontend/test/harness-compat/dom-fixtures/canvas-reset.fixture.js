const { recordRun } = require("./record-run");

recordRun(__filename);

// In a given order, canvas-keeper.fixture.js runs just before this file, in
// the same process. In other runs, this file can run on its own.
const isGivenOrder = process.env.HARNESS_COMPAT_ORDER !== undefined;

test("jest.resetAllMocks does not reach the mocks of an earlier file", () => {
  const kept = process.keptCanvasContext;
  if (isGivenOrder) {
    expect(kept).toBeDefined();
  }
  jest.resetAllMocks();
  if (kept) {
    expect(kept.measureText("x")).toBeDefined();
  }
});
