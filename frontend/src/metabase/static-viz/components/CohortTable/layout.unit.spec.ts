import {
  MAX_COHORTS,
  MIN_LABEL_WIDTH,
  getCohortTableLayout,
  getCohortTableNote,
} from "./layout";

const LABEL_WIDTH = 120;
const INITIAL_COUNT_WIDTH = 78;
const PERIOD_WIDTH = 60;

type WidthOpts = {
  periodCount: number;
  periodWidth?: number;
  hasInitialCount?: boolean;
};

// The padding on both sides, the lead columns with a gap after each, and the
// periods with a gap between them.
const getWidth = ({
  periodCount,
  periodWidth = PERIOD_WIDTH,
  hasInitialCount = true,
}: WidthOpts) =>
  8 +
  (LABEL_WIDTH + 1) +
  (hasInitialCount ? INITIAL_COUNT_WIDTH + 1 : 0) +
  periodCount * (periodWidth + 1) -
  1;

// The padding, the header row, and a gap and a row per cohort.
const getHeight = (cohortCount: number) => 38 + cohortCount * 31;
const NOTE_HEIGHT = 28;

type LayoutOpts = Partial<Parameters<typeof getCohortTableLayout>[0]> & {
  periodCount?: number;
};

const getLayout = ({ periodCount = 5, ...opts }: LayoutOpts = {}) =>
  getCohortTableLayout({
    cohortCount: 10,
    getPeriodWidths: () => Array<number>(periodCount).fill(PERIOD_WIDTH),
    labelWidth: LABEL_WIDTH,
    initialCountWidth: INITIAL_COUNT_WIDTH,
    width: getWidth({ periodCount: 5 }),
    height: undefined,
    fitWithinBounds: false,
    ...opts,
  });

describe("getCohortTableLayout", () => {
  describe("an image that grows", () => {
    it("draws every cohort and period that fits the width, without a note", () => {
      expect(getLayout()).toEqual({
        cohortCount: 10,
        periodCount: 5,
        periodWidth: PERIOD_WIDTH,
        labelWidth: LABEL_WIDTH,
        hasInitialCount: true,
        hasNote: false,
        height: 348,
      });
    });

    it("grows with its cohorts", () => {
      expect(getLayout({ cohortCount: 90 })).toMatchObject({
        cohortCount: 90,
        height: 2828,
      });
    });

    it("draws only the periods that fit the width, with a note", () => {
      expect(getLayout({ periodCount: 12 })).toMatchObject({
        cohortCount: 10,
        periodCount: 5,
        periodWidth: PERIOD_WIDTH,
        hasNote: true,
        height: 348 + NOTE_HEIGHT,
      });
      expect(
        getLayout({ periodCount: 12, width: getWidth({ periodCount: 5 }) - 1 })
          .periodCount,
      ).toBe(4);
    });

    it("gives the shown periods the width of the widest of them, not of one that isn't shown", () => {
      const getPeriodWidths = () => [50, 40, 60, 40, 90, 40];
      const getFitted = (width: number) =>
        getLayout({ getPeriodWidths, width });

      expect(
        getFitted(getWidth({ periodCount: 4, periodWidth: 60 })),
      ).toMatchObject({ periodCount: 4, periodWidth: 60, hasNote: true });
      expect(
        getFitted(getWidth({ periodCount: 5, periodWidth: 90 }) - 1),
      ).toMatchObject({ periodCount: 4, periodWidth: 60 });
      expect(
        getFitted(getWidth({ periodCount: 5, periodWidth: 90 })),
      ).toMatchObject({ periodCount: 5, periodWidth: 90 });
    });

    it("stops at the most cohorts an image can have, with a note", () => {
      expect(getLayout({ cohortCount: MAX_COHORTS })).toMatchObject({
        cohortCount: MAX_COHORTS,
        hasNote: false,
      });
      expect(getLayout({ cohortCount: MAX_COHORTS + 1 })).toMatchObject({
        cohortCount: MAX_COHORTS,
        hasNote: true,
        height: getHeight(MAX_COHORTS) + NOTE_HEIGHT,
      });
    });

    it("ignores a height it isn't told to fit", () => {
      expect(getLayout({ height: 100 })).toMatchObject({
        cohortCount: 10,
        height: 348,
      });
    });
  });

  describe("a narrow image", () => {
    it("drops the initial count when fewer than three periods fit beside it", () => {
      expect(
        getLayout({ periodCount: 12, width: getWidth({ periodCount: 3 }) }),
      ).toMatchObject({ periodCount: 3, hasInitialCount: true });
      expect(
        getLayout({ periodCount: 12, width: getWidth({ periodCount: 2 }) }),
      ).toMatchObject({
        periodCount: 3,
        labelWidth: LABEL_WIDTH,
        hasInitialCount: false,
        hasNote: true,
      });
    });

    it("keeps the initial count beside fewer than three periods when they are all there are", () => {
      expect(
        getLayout({ periodCount: 2, width: getWidth({ periodCount: 2 }) }),
      ).toMatchObject({
        periodCount: 2,
        hasInitialCount: true,
        hasNote: false,
      });
    });

    it("drops the initial count when the only period doesn't fit beside it", () => {
      const width = getWidth({ periodCount: 1 });

      expect(getLayout({ periodCount: 1, width })).toMatchObject({
        periodCount: 1,
        hasInitialCount: true,
      });
      expect(getLayout({ periodCount: 1, width: width - 1 })).toMatchObject({
        periodCount: 1,
        labelWidth: LABEL_WIDTH,
        hasInitialCount: false,
        hasNote: false,
      });
    });

    it("has no initial count to drop when the card hides it", () => {
      expect(
        getLayout({
          initialCountWidth: null,
          width: getWidth({ periodCount: 5, hasInitialCount: false }),
        }),
      ).toMatchObject({ periodCount: 5, hasInitialCount: false });
    });

    it("shortens the labels to keep one period", () => {
      const width = getWidth({ periodCount: 1, hasInitialCount: false });

      expect(getLayout({ width })).toMatchObject({
        periodCount: 1,
        labelWidth: LABEL_WIDTH,
        hasInitialCount: false,
      });
      expect(getLayout({ width: width - 30 })).toMatchObject({
        periodCount: 1,
        periodWidth: PERIOD_WIDTH,
        labelWidth: LABEL_WIDTH - 30,
      });
      expect(getLayout({ width: 50 }).labelWidth).toBe(MIN_LABEL_WIDTH);
    });
  });

  describe("an image that fits a box", () => {
    const getFitted = (opts: LayoutOpts) =>
      getLayout({ fitWithinBounds: true, ...opts });

    it("draws every cohort when they fit, and keeps the box's height", () => {
      expect(getFitted({ height: getHeight(10) + 40 })).toMatchObject({
        cohortCount: 10,
        periodCount: 5,
        hasNote: false,
        height: getHeight(10) + 40,
      });
    });

    it("draws the cohorts that fit above the note", () => {
      const height = getHeight(6) + NOTE_HEIGHT;

      expect(getFitted({ height })).toMatchObject({
        cohortCount: 6,
        hasNote: true,
        height,
      });
      expect(getFitted({ height: height - 1 }).cohortCount).toBe(5);
    });

    it("leaves room for the note when only the periods are cut", () => {
      expect(
        getFitted({ periodCount: 12, height: getHeight(10) }),
      ).toMatchObject({ cohortCount: 9, periodCount: 5, hasNote: true });
    });

    it("draws only the periods that the shown cohorts have", () => {
      // The latest cohorts of a table have reached fewer periods.
      const getPeriodWidths = (shownCohortCount: number) =>
        Array<number>(shownCohortCount).fill(PERIOD_WIDTH);

      expect(
        getFitted({ getPeriodWidths, height: getHeight(3) + NOTE_HEIGHT }),
      ).toMatchObject({ cohortCount: 3, periodCount: 3, hasNote: true });
    });

    it("isn't held to the most cohorts of an image that grows", () => {
      expect(
        getFitted({
          cohortCount: MAX_COHORTS + 50,
          height: getHeight(MAX_COHORTS + 50),
        }).cohortCount,
      ).toBe(MAX_COHORTS + 50);
    });

    it("keeps one cohort, without the note, in a box too short for both", () => {
      const height = getHeight(1) + NOTE_HEIGHT;

      expect(getFitted({ height })).toMatchObject({
        cohortCount: 1,
        hasNote: true,
      });
      expect(getFitted({ height: height - 1 })).toMatchObject({
        cohortCount: 1,
        hasNote: false,
        height: height - 1,
      });
      expect(getFitted({ height: 20 })).toMatchObject({
        cohortCount: 1,
        hasNote: false,
      });
    });
  });
});

describe("getCohortTableNote", () => {
  const ALL = { shown: 10, total: 10 };
  const SOME_COHORTS = { shown: 12, total: 90 };
  const SOME_PERIODS = { shown: 8, total: 23 };

  it.each([
    [true, "Showing the latest 12 of 90 cohorts"],
    [false, "Showing the first 12 of 90 cohorts"],
  ])(
    "says which cohorts are shown, the latest: %s",
    (keepsLatestCohorts, note) => {
      expect(
        getCohortTableNote({
          cohorts: SOME_COHORTS,
          periods: ALL,
          keepsLatestCohorts,
          periodUnit: "week",
        }),
      ).toBe(note);
    },
  );

  it.each([
    ["day", "Showing the first 8 of 23 days"],
    ["week", "Showing the first 8 of 23 weeks"],
    ["month", "Showing the first 8 of 23 months"],
    ["quarter", "Showing the first 8 of 23 periods"],
    [undefined, "Showing the first 8 of 23 periods"],
  ] as const)("names the periods by their unit: %s", (periodUnit, note) => {
    expect(
      getCohortTableNote({
        cohorts: ALL,
        periods: SOME_PERIODS,
        keepsLatestCohorts: true,
        periodUnit,
      }),
    ).toBe(note);
  });

  it("says both when both are cut", () => {
    expect(
      getCohortTableNote({
        cohorts: SOME_COHORTS,
        periods: SOME_PERIODS,
        keepsLatestCohorts: true,
        periodUnit: "week",
      }),
    ).toBe(
      "Showing the latest 12 of 90 cohorts. Showing the first 8 of 23 weeks",
    );
  });
});
