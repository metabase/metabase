const { leaveReactStuck, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

test("fails, because it leaves React stuck", () => {
  expect(() => leaveReactStuck()).toThrow();
});

test("is skipped, because React cannot render", () => {
  expect(renderParagraph()).toBe("ok");
});
