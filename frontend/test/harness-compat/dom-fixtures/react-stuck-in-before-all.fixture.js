const { leaveReactStuck, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

describe("a block", () => {
  beforeAll(() => {
    leaveReactStuck();
  });
  test("fails with its beforeAll hook", () => {});
});

describe("a later block", () => {
  test("is skipped, because React cannot render", () => {
    expect(renderParagraph()).toBe("ok");
  });
});
