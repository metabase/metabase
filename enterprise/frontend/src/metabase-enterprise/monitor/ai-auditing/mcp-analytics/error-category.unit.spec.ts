import {
  getErrorCategoryChartLabel,
  getErrorCategoryLabel,
} from "./error-category";

describe("getErrorCategoryLabel", () => {
  it("labels a stored category", () => {
    expect(getErrorCategoryLabel("query_failed")).toBe("Query failed");
    expect(getErrorCategoryLabel("invalid_arguments")).toBe(
      "Invalid arguments",
    );
  });

  it("shows a category it doesn't know as stored", () => {
    expect(getErrorCategoryLabel("rate_limited")).toBe("rate_limited");
  });

  it("returns null when the call has no category", () => {
    expect(getErrorCategoryLabel(null)).toBeNull();
    expect(getErrorCategoryLabel("")).toBeNull();
  });
});

describe("getErrorCategoryChartLabel", () => {
  it("groups failed calls without a category as Unclassified", () => {
    expect(getErrorCategoryChartLabel(null)).toBe("Unclassified");
  });

  it("labels a stored category like the events table", () => {
    expect(getErrorCategoryChartLabel("not_found")).toBe("Not found");
  });
});
