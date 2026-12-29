import { expectBlockedCapturedApi } from "./expect-blocked-captured-api";

describe("custom visualization sandbox blocks the Observable when() API", () => {
  it("replaces EventTarget.prototype.when with a function that throws", async () => {
    await expectBlockedCapturedApi({
      target: EventTarget.prototype,
      name: "when",
      pluginId: 3,
      message: "blocked API call: EventTarget.when",
    });
  });
});
