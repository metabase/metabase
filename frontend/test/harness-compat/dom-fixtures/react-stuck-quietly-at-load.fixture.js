const { leaveReactStuckQuietly, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

leaveReactStuckQuietly();

test("is skipped, because the file left React stuck", () => {
  expect(renderParagraph()).toBe("ok");
});
