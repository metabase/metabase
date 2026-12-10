import { setupBasename } from "__support__/basename";

import { stripBasename } from "./basename";

describe("stripBasename", () => {
  it.each([
    ["/metabase/question/1", "/metabase", "/question/1"],
    ["/metabase", "/metabase", "/"],
    ["/metabase/", "/metabase/", "/"],
    ["/Metabase/question/1", "/metabase", "/question/1"],
    ["/metabase-other/question/1", "/metabase", "/metabase-other/question/1"],
    ["/question/1", "/metabase", "/question/1"],
    ["/question/1", "/", "/question/1"],
    ["/question/1", "", "/question/1"],
  ])("strips %j with basename %j to %j", (pathname, basename, expected) => {
    expect(stripBasename(pathname, basename)).toBe(expected);
  });

  describe("without an explicit basename", () => {
    setupBasename("/metabase");

    it("strips the app basename", () => {
      expect(stripBasename("/metabase/collection/5")).toBe("/collection/5");
    });
  });
});
