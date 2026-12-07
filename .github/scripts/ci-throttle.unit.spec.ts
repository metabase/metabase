import {
  parseThrottleInterval,
  readCommitCount,
  shouldThrottle,
} from "./ci-throttle";

describe("parseThrottleInterval", () => {
  it("accepts an integer of 2 or more", () => {
    expect(parseThrottleInterval("2")).toBe(2);
    expect(parseThrottleInterval("3")).toBe(3);
    expect(parseThrottleInterval(" 5 ")).toBe(5);
  });

  it.each([undefined, "", " ", "0", "1", "-3", "2.5", "true", "{}", "x"])(
    "turns throttling off for %p",
    (raw) => {
      expect(parseThrottleInterval(raw)).toBeNull();
    },
  );
});

describe("shouldThrottle", () => {
  it("runs exactly one of every N consecutive commits", () => {
    const decisions = [100, 101, 102, 103, 104, 105].map((commitCount) =>
      shouldThrottle({ interval: 3, commitCount }),
    );
    expect(decisions).toEqual([true, true, false, true, true, false]);
  });
});

describe("readCommitCount", () => {
  const response = (totalCount: unknown) => ({
    data: { repository: { object: { history: { totalCount } } } },
  });

  it("reads the commit history count", () => {
    expect(readCommitCount(response(1234))).toBe(1234);
  });

  it.each([
    ["a missing commit", { data: { repository: { object: null } } }],
    ["a GraphQL error", { errors: [{ message: "Bad credentials" }] }],
    ["a zero count", response(0)],
    ["a non-numeric count", response("12")],
  ])("throws on %s", (_name, body) => {
    expect(() => readCommitCount(body)).toThrow(
      "Unexpected commit history response",
    );
  });
});
