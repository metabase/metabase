const { recordRun } = require("./record-run");
const { leaveReactStuck, renderParagraph } = require("./react-helpers");

recordRun(__filename);

test("leaves React inside a commit", () => {
  leaveReactStuck();
});

test("is skipped, because React cannot render", () => {
  expect(renderParagraph()).toBe("ok");
});

describe("a later block", () => {
  beforeAll(() => renderParagraph());
  test("is skipped too", () => {});
});
