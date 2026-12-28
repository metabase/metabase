import {
  CHART_HEIGHT,
  LABEL_HEIGHT,
  MIN_FITTED_CHART_HEIGHT,
  NOTE_HEIGHT,
  getSmallMultiplesLayout,
} from "./layout";

const SLOT_HEIGHT = LABEL_HEIGHT + MIN_FITTED_CHART_HEIGHT;
const LEGEND_HEIGHT = 36;

describe("getSmallMultiplesLayout", () => {
  describe("an image that grows with its charts", () => {
    it("gives every chart the same height, below the legend", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 3,
          groupCount: 3,
          legendHeight: LEGEND_HEIGHT,
          height: undefined,
          fitWithinBounds: false,
        }),
      ).toEqual({
        chartCount: 3,
        chartHeight: CHART_HEIGHT,
        hasNote: false,
        height: LEGEND_HEIGHT + 3 * (LABEL_HEIGHT + CHART_HEIGHT),
      });
    });

    it("adds room for the note when groups are left out", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 3,
          groupCount: 5,
          legendHeight: 0,
          height: undefined,
          fitWithinBounds: false,
        }),
      ).toEqual({
        chartCount: 3,
        chartHeight: CHART_HEIGHT,
        hasNote: true,
        height: 3 * (LABEL_HEIGHT + CHART_HEIGHT) + NOTE_HEIGHT,
      });
    });

    it("ignores a height it doesn't have to fit", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 2,
          groupCount: 2,
          legendHeight: 0,
          height: 100,
          fitWithinBounds: false,
        }).height,
      ).toBe(2 * (LABEL_HEIGHT + CHART_HEIGHT));
    });
  });

  describe("an image that fits a box", () => {
    it("shares the height between the charts when they all fit", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 2,
          groupCount: 2,
          legendHeight: LEGEND_HEIGHT,
          height: LEGEND_HEIGHT + 600,
          fitWithinBounds: true,
        }),
      ).toEqual({
        chartCount: 2,
        chartHeight: 300 - LABEL_HEIGHT,
        hasNote: false,
        height: LEGEND_HEIGHT + 600,
      });
    });

    it("draws only the charts that stay readable, and leaves room for the note", () => {
      const height = LEGEND_HEIGHT + 2 * SLOT_HEIGHT + NOTE_HEIGHT;

      expect(
        getSmallMultiplesLayout({
          chartCount: 5,
          groupCount: 5,
          legendHeight: LEGEND_HEIGHT,
          height,
          fitWithinBounds: true,
        }),
      ).toEqual({
        chartCount: 2,
        chartHeight: MIN_FITTED_CHART_HEIGHT,
        hasNote: true,
        height,
      });
    });

    it("drops a chart when the note would leave it too short", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 5,
          groupCount: 5,
          legendHeight: 0,
          height: 2 * SLOT_HEIGHT,
          fitWithinBounds: true,
        }),
      ).toMatchObject({ chartCount: 1, hasNote: true });
    });

    it("notes the groups that the chart limit left out, even when every chart fits", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 2,
          groupCount: 9,
          legendHeight: 0,
          height: 2 * SLOT_HEIGHT + NOTE_HEIGHT,
          fitWithinBounds: true,
        }),
      ).toMatchObject({ chartCount: 2, hasNote: true });
    });

    it("draws one chart in a box too short for it", () => {
      expect(
        getSmallMultiplesLayout({
          chartCount: 3,
          groupCount: 3,
          legendHeight: 0,
          height: 60,
          fitWithinBounds: true,
        }),
      ).toEqual({
        chartCount: 1,
        chartHeight: 60 - NOTE_HEIGHT - LABEL_HEIGHT,
        hasNote: true,
        height: 60,
      });
    });
  });
});
