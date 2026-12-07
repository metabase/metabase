const { leaveReactStuck, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

describe("a block", () => {
  afterAll(() => {
    leaveReactStuck();
  });
  test("passes before its afterAll hook leaves React stuck", () => {});
});

describe("a later block", () => {
  test("is skipped, because React cannot render", () => {
    expect(renderParagraph()).toBe("ok");
  });
});
