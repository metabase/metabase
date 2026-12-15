const { leaveReactStuckQuietly, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

describe("a block", () => {
  afterAll(() => {
    leaveReactStuckQuietly();
  });
  test("passes before its afterAll hook leaves React stuck", () => {});
});

describe("a later block", () => {
  test("is skipped, because React cannot render", () => {
    expect(renderParagraph()).toBe("ok");
  });
});
