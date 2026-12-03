import { getItemFromLink } from "./item";

describe("getItemFromLink", () => {
  it.each([
    ["http://localhost:3000/dashboard/12-sales-overview", "dashboard/12"],
    ["/question/133-orders-by-state", "question/133"],
    ["/model/5-people", "question/5"],
    ["/metric/6", "question/6"],
    ["/collection/7-reports?tab=1", "collection/7"],
    ["/collection/root", "collection/root"],
    ["http://localhost:3000/", "collection/all"],
  ])("reads %s as %s", (link, item) => {
    expect(getItemFromLink(link)).toBe(item);
  });

  it.each([
    "http://localhost:3000/metabase/dashboard/12-sales-overview",
    "/dashboard/12-sales-overview",
  ])("reads %s as dashboard/12 on an instance under /metabase", (link) => {
    window.MetabaseRoot = "/metabase/";

    expect(getItemFromLink(link)).toBe("dashboard/12");

    window.MetabaseRoot = undefined;
  });

  it.each([
    "",
    "hello",
    "42",
    "abcdefghijklmnopqrstu",
    "/admin/settings",
    "/dashboard/abc",
    "/question/",
  ])("reads %p as no item", (link) => {
    expect(getItemFromLink(link)).toBe("not-found");
  });
});
