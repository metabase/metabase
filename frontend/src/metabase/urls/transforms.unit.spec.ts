import {
  newTransformFromCard,
  transform,
  transformRun,
  transformTest,
  transformTestRuns,
} from "./transforms";

describe("urls > transforms", () => {
  it("should return transform URLs with a slug when the name is given", () => {
    const opts = { id: 12, name: "Daily Revenue" };
    expect(transform(opts)).toBe("/data-studio/transforms/12-daily-revenue");
    expect(transformRun(opts)).toBe(
      "/data-studio/transforms/12-daily-revenue/run",
    );
    expect(transformTest(opts, 4)).toBe(
      "/data-studio/transforms/12-daily-revenue/tests/4",
    );
    expect(transformTestRuns(opts, 4, { page: 1 })).toBe(
      "/data-studio/transforms/12-daily-revenue/tests/4/runs?page=1",
    );
  });

  it("should return transform URLs without a slug when there is no name", () => {
    expect(transform({ id: 12 })).toBe("/data-studio/transforms/12");
  });

  it("should return the new-transform URL of a card with its slug", () => {
    expect(newTransformFromCard({ id: 5, name: "Orders" })).toBe(
      "/data-studio/transforms/new/card/5-orders",
    );
  });
});
