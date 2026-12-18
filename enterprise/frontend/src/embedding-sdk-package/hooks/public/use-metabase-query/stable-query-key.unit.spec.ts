import { stableStringifyQuery } from "./stable-query-key";

describe("stableStringifyQuery", () => {
  it("writes the keys of every object in order, and every other value as JSON does", () => {
    expect(
      stableStringifyQuery([
        { b: 1, a: [{ d: "x", c: null }], e: true },
        "first",
      ]),
    ).toBe('[{"a":[{"c":null,"d":"x"}],"b":1,"e":true},"first"]');
  });

  it("writes a date as its ISO string, as RTK Query's keys do, so that another date gives another key", () => {
    const january = stableStringifyQuery({
      from: new Date("2026-01-01T00:00:00Z"),
    });

    expect(january).toBe('{"from":"2026-01-01T00:00:00.000Z"}');
    expect(
      stableStringifyQuery({ from: new Date("2026-02-01T00:00:00Z") }),
    ).not.toBe(january);
  });
});
