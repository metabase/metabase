import {
  parseThrottleInterval,
  readCommitCounts,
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

// Throttle decisions for consecutive pushes of the given sizes from `startCount` commits.
const decide = ({
  interval,
  startCount,
  pushSizes,
}: {
  interval: number;
  startCount: number;
  pushSizes: number[];
}) =>
  pushSizes.reduce<{ count: number; throttled: boolean[] }>(
    ({ count, throttled }, size) => ({
      count: count + size,
      throttled: [
        ...throttled,
        shouldThrottle({
          interval,
          headCount: count + size,
          beforeCount: count,
        }),
      ],
    }),
    { count: startCount, throttled: [] },
  ).throttled;

describe("shouldThrottle", () => {
  it("runs exactly one of every N single-commit pushes", () => {
    expect(
      decide({ interval: 3, startCount: 99, pushSizes: [1, 1, 1, 1, 1, 1] }),
    ).toEqual([true, true, false, true, true, false]);
  });

  // Each of these sequences skips every push under a check of the head count alone.
  it.each([
    {
      interval: 2,
      pushSizes: [2, 2, 2, 2],
      expected: [false, false, false, false],
    },
    {
      interval: 3,
      pushSizes: [3, 3, 3, 3],
      expected: [false, false, false, false],
    },
    {
      interval: 3,
      pushSizes: [1, 2, 1, 2, 1, 2],
      expected: [true, false, true, false, true, false],
    },
  ])(
    "runs every push that passes a multiple of $interval (pushes of $pushSizes)",
    ({ interval, pushSizes, expected }) => {
      expect(decide({ interval, startCount: 47281, pushSizes })).toEqual(
        expected,
      );
    },
  );

  it("runs a push that jumps past several multiples, such as a merge commit", () => {
    expect(
      shouldThrottle({ interval: 3, headCount: 140, beforeCount: 100 }),
    ).toBe(false);
  });

  it("runs CI when the before count is missing or not behind the head", () => {
    expect(
      shouldThrottle({ interval: 3, headCount: 101, beforeCount: null }),
    ).toBe(false);
    expect(
      shouldThrottle({ interval: 3, headCount: 101, beforeCount: 101 }),
    ).toBe(false);
    expect(
      shouldThrottle({ interval: 3, headCount: 101, beforeCount: 105 }),
    ).toBe(false);
  });
});

describe("readCommitCounts", () => {
  const commit = (totalCount: unknown) => ({ history: { totalCount } });
  const response = (repository: unknown) => ({ data: { repository } });

  it("reads the head and before counts", () => {
    expect(
      readCommitCounts(response({ head: commit(1234), before: commit(1233) })),
    ).toEqual({ headCount: 1234, beforeCount: 1233 });
  });

  it.each([
    ["was not queried", response({ head: commit(1234) })],
    ["is missing", response({ head: commit(1234), before: null })],
  ])("returns a null before count when the before commit %s", (_name, body) => {
    expect(readCommitCounts(body)).toEqual({
      headCount: 1234,
      beforeCount: null,
    });
  });

  it.each([
    ["a missing head commit", response({ head: null })],
    ["a GraphQL error", { errors: [{ message: "Bad credentials" }] }],
    ["a zero head count", response({ head: commit(0) })],
    ["a non-numeric head count", response({ head: commit("12") })],
  ])("throws on %s", (_name, body) => {
    expect(() => readCommitCounts(body)).toThrow(
      "Unexpected commit history response",
    );
  });
});
