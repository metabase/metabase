import {
  GAP,
  MAX_COHORTS,
  NOTE_HEIGHT,
  PADDING,
  ROW_HEIGHT,
  getCohortTableLayout,
  getCohortTableNote,
} from "./layout";

const LEAD_WIDTH = 200;
const PERIOD_WIDTH = 60;

const getWidth = (periodCount: number, periodWidth = PERIOD_WIDTH) =>
  PADDING * 2 + LEAD_WIDTH + periodCount * (periodWidth + GAP) - GAP;

const getHeight = (cohortCount: number, hasNote = false) =>
  PADDING * 2 +
  ROW_HEIGHT +
  cohortCount * (GAP + ROW_HEIGHT) +
  (hasNote ? NOTE_HEIGHT : 0);

type LayoutOpts = Partial<Parameters<typeof getCohortTableLayout>[0]> & {
  periodCount?: number;
};

const getLayout = ({ periodCount = 5, ...opts }: LayoutOpts = {}) =>
  getCohortTableLayout({
    cohortCount: 10,
    getPeriodWidths: () => Array<number>(periodCount).fill(PERIOD_WIDTH),
    leadWidth: LEAD_WIDTH,
    width: getWidth(5),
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
        hasNote: false,
        height: getHeight(10),
      });
    });

    it("grows with its cohorts", () => {
      expect(getLayout({ cohortCount: 90 })).toMatchObject({
        cohortCount: 90,
        height: getHeight(90),
      });
    });

    it("draws only the periods that fit the width, with a note", () => {
      expect(getLayout({ periodCount: 12 })).toEqual({
        cohortCount: 10,
        periodCount: 5,
        periodWidth: PERIOD_WIDTH,
        hasNote: true,
        height: getHeight(10, true),
      });
      expect(
        getLayout({ periodCount: 12, width: getWidth(5) - 1 }).periodCount,
      ).toBe(4);
    });

    it("gives the shown periods the width of the widest of them, not of one that isn't shown", () => {
      const getPeriodWidths = () => [50, 40, 60, 40, 90, 40];

      expect(
        getLayout({ getPeriodWidths, width: getWidth(4, 60) }),
      ).toMatchObject({ periodCount: 4, periodWidth: 60, hasNote: true });
      expect(
        getLayout({ getPeriodWidths, width: getWidth(5, 90) - 1 }),
      ).toMatchObject({ periodCount: 4, periodWidth: 60 });
      expect(
        getLayout({ getPeriodWidths, width: getWidth(5, 90) }),
      ).toMatchObject({ periodCount: 5, periodWidth: 90 });
    });

    it("stops at the most cohorts an image can have, with a note", () => {
      expect(getLayout({ cohortCount: MAX_COHORTS })).toMatchObject({
        cohortCount: MAX_COHORTS,
        hasNote: false,
      });
      expect(getLayout({ cohortCount: MAX_COHORTS + 1 })).toEqual({
        cohortCount: MAX_COHORTS,
        periodCount: 5,
        periodWidth: PERIOD_WIDTH,
        hasNote: true,
        height: getHeight(MAX_COHORTS, true),
      });
    });

    it("ignores a height it isn't told to fit", () => {
      expect(getLayout({ height: 100 })).toMatchObject({
        cohortCount: 10,
        height: getHeight(10),
      });
    });

    it("draws one period in a width too small for one", () => {
      expect(getLayout({ width: 50 })).toMatchObject({
        periodCount: 1,
        periodWidth: PERIOD_WIDTH,
      });
    });
  });

  describe("an image that fits a box", () => {
    const getFitted = (opts: LayoutOpts) =>
      getLayout({ fitWithinBounds: true, ...opts });

    it("draws every cohort when they fit, and keeps the box's height", () => {
      expect(getFitted({ height: getHeight(10) + 40 })).toEqual({
        cohortCount: 10,
        periodCount: 5,
        periodWidth: PERIOD_WIDTH,
        hasNote: false,
        height: getHeight(10) + 40,
      });
    });

    it("draws the cohorts that fit above the note", () => {
      expect(getFitted({ height: getHeight(6, true) })).toMatchObject({
        cohortCount: 6,
        hasNote: true,
        height: getHeight(6, true),
      });
      expect(getFitted({ height: getHeight(6, true) - 1 }).cohortCount).toBe(5);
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
        getFitted({ getPeriodWidths, height: getHeight(3, true) }),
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

    it("draws one cohort in a box too short for one", () => {
      expect(getFitted({ height: 20 })).toMatchObject({
        cohortCount: 1,
        hasNote: true,
        height: 20,
      });
    });
  });
});

describe("getCohortTableNote", () => {
  const ALL = { shown: 10, total: 10 };
  const SOME_COHORTS = { shown: 12, total: 90 };
  const SOME_PERIODS = { shown: 8, total: 23 };

  it("has nothing to say about a whole table", () => {
    expect(
      getCohortTableNote({
        cohorts: ALL,
        periods: ALL,
        keepsLatestCohorts: true,
        periodUnit: "week",
      }),
    ).toBeNull();
  });

  it.each([
    [true, "Showing the latest 12 of 90 cohorts."],
    [false, "Showing the first 12 of 90 cohorts."],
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
    ["day", "Showing the first 8 of 23 days."],
    ["week", "Showing the first 8 of 23 weeks."],
    ["month", "Showing the first 8 of 23 months."],
    ["quarter", "Showing the first 8 of 23 periods."],
    [undefined, "Showing the first 8 of 23 periods."],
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
      "Showing the latest 12 of 90 cohorts. Showing the first 8 of 23 weeks.",
    );
  });
});
