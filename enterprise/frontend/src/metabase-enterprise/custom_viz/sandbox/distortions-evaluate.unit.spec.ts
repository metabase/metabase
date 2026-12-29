import { getNextId } from "__support__/utils";

import { expectBlockedCapturedApi } from "./expect-blocked-captured-api";

describe("custom visualization sandbox blocks document.evaluate (XPath)", () => {
  it("replaces Document.prototype.evaluate with a function that throws", async () => {
    await expectBlockedCapturedApi({
      target: Document.prototype,
      name: "evaluate",
      pluginId: getNextId(),
      message: "blocked API call: Document.evaluate",
    });
  });
});
