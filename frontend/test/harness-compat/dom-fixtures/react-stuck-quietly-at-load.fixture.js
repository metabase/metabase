const { leaveReactStuckQuietly, renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

leaveReactStuckQuietly();

// The file is skipped as a whole, so its hooks do not run either.
beforeAll(() => {
  throw new Error("This hook must not run");
});

test("is skipped, because the file left React stuck", () => {
  expect(renderParagraph()).toBe("ok");
});

test("is skipped too", () => {});
