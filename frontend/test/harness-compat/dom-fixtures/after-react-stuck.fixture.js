const { renderParagraph } = require("./react-helpers");
const { recordRun } = require("./record-run");

recordRun(__filename);

test("renders in a new worker", () => {
  expect(renderParagraph()).toBe("ok");
});
