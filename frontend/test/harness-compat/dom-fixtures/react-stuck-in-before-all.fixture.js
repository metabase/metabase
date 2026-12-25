const { leaveReactStuckQuietly, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

describe("a block", () => {
  beforeAll(() => {
    leaveReactStuckQuietly();
  });
  test("fails with its beforeAll hook", () => {});
});

describe("a later block", () => {
  test("is skipped, because React cannot render", () => {
    expect(renderParagraph()).toBe("ok");
  });
});
