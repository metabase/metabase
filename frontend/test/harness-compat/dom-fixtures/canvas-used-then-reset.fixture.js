const { recordRun } = require("./record-run");

recordRun(__filename);

// In a given order, canvas-keeper.fixture.js runs before this file, in the
// same process. In other runs, this file can run on its own.
const isGivenOrder = process.env.HARNESS_COMPAT_ORDER !== undefined;

test("jest.resetAllMocks strips a kept context that the file has used, also after jest.clearAllMocks", () => {
  const kept = process.keptCanvasContext;
  if (isGivenOrder) {
    expect(kept).toBeDefined();
  }
  kept?.measureText("x");
  jest.clearAllMocks();
  jest.resetAllMocks();
  if (kept) {
    expect(kept.measureText("x")).toBeUndefined();
  }
});
