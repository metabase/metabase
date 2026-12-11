import { getItemFromLink } from "./item";

describe("getItemFromLink", () => {
  it.each([
    ["http://localhost/dashboard/12-sales-overview", "dashboard/12"],
    ["/question/133-orders-by-state", "question/133"],
    ["/model/5-people", "question/5"],
    ["/metric/6", "question/6"],
    ["/collection/7-reports?tab=1", "collection/7"],
    ["/collection/root", "collection/root"],
    ["http://localhost/", "collection/all"],
    ["", "collection/all"],
    ["   ", "collection/all"],
  ])("reads %p as %s", (link, item) => {
    expect(getItemFromLink(link)).toBe(item);
  });

  it.each([
    "http://localhost/metabase/dashboard/12-sales-overview",
    "/dashboard/12-sales-overview",
  ])("reads %s as dashboard/12 on an instance under /metabase", (link) => {
    window.MetabaseRoot = "/metabase/";

    expect(getItemFromLink(link)).toBe("dashboard/12");

    window.MetabaseRoot = undefined;
  });

  it.each([
    "hello",
    "42",
    "abcdefghijklmnopqrstu",
    "/admin/settings",
    "/dashboard/abc",
    "/question/",
  ])("reads %p as no item", (link) => {
    expect(getItemFromLink(link)).toBe("not-found");
  });

  it("reads https://other.example.com/question/1 as no item, though this instance's http://localhost/question/1 is question/1", () => {
    expect(getItemFromLink("http://localhost/question/1")).toBe("question/1");
    expect(getItemFromLink("https://other.example.com/question/1")).toBe(
      "not-found",
    );
  });
});
