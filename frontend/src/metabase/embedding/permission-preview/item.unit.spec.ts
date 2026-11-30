import {
  getContentUrl,
  getItemFromContentPath,
  getItemFromLink,
  isContentPath,
  parseItem,
} from "./item";

describe("content path", () => {
  const originalRoot = window.MetabaseRoot;

  afterEach(() => {
    window.MetabaseRoot = originalRoot;
  });

  it("round-trips an item through the content document's path", () => {
    const url = getContentUrl("question/12");

    expect(url).toBe("/embed/permission-preview-content/question/12");
    expect(isContentPath(url)).toBe(true);
    expect(getItemFromContentPath(url)).toBe("question/12");
  });

  it("is built from the instance's subpath", () => {
    window.MetabaseRoot = "/metabase/";

    const url = getContentUrl("question/12");

    expect(url).toBe("/metabase/embed/permission-preview-content/question/12");
    expect(isContentPath(url)).toBe(true);
    expect(getItemFromContentPath(url)).toBe("question/12");
  });

  it("is not the path of the other embed pages, or of the same page outside the subpath", () => {
    expect(isContentPath("/embed/question/abc")).toBe(false);
    expect(isContentPath("/embed/permission-preview-content")).toBe(false);

    window.MetabaseRoot = "/metabase/";

    expect(isContentPath("/embed/permission-preview-content/question/12")).toBe(
      false,
    );
  });
});

describe("parseItem", () => {
  it("reads a question", () => {
    expect(parseItem("question/133")).toEqual({ type: "question", id: 133 });
  });

  it("reads anything else as no item", () => {
    expect(parseItem("not-found")).toBeNull();
    expect(parseItem("dashboard/12")).toBeNull();
    expect(parseItem("question/1x")).toBeNull();
    expect(parseItem("question/")).toBeNull();
  });
});

describe("getItemFromLink", () => {
  const originalRoot = window.MetabaseRoot;

  afterEach(() => {
    window.MetabaseRoot = originalRoot;
  });

  it.each([
    ["http://localhost:3000/question/7-orders", "question/7"],
    ["http://localhost:3000/question/7", "question/7"],
    ["/question/7-orders?state=TX#hash", "question/7"],
    ["/model/8-people", "question/8"],
    ["/metric/9-revenue", "question/9"],
  ])("reads %s as %s", (link, item) => {
    expect(getItemFromLink(link)).toBe(item);
  });

  it("reads a link on an instance served from a subpath", () => {
    window.MetabaseRoot = "/metabase/";

    expect(getItemFromLink("https://example.com/metabase/question/7-a")).toBe(
      "question/7",
    );
  });

  it.each(["/dashboard/7-sales", "/question/new", ""])(
    "is no question for %p",
    (link) => {
      expect(getItemFromLink(link)).toBeNull();
    },
  );
});
