import _ from "underscore";

import { checkNotNull } from "metabase/utils/types";

import {
  SCALAR_SIZE_TIERS,
  type ScalarSizeTier,
  getComparisonListShift,
  getScalarSizeTier,
  getScalarValueFontSize,
  getScalarValueHeight,
} from "./sizing";

describe("getScalarSizeTier", () => {
  it("returns the smallest tier for tiny cards", () => {
    expect(getScalarSizeTier(80, 80)).toBe(
      SCALAR_SIZE_TIERS[SCALAR_SIZE_TIERS.length - 1],
    );
    expect(getScalarSizeTier(0, 0).size).toBe(100);
  });

  it("requires both dimensions to fit before upgrading the tier", () => {
    // wide but short card stays on the tier its height allows
    expect(getScalarSizeTier(800, 130).size).toBe(200);
    // tall but narrow card stays on the tier its width allows
    expect(getScalarSizeTier(180, 800).size).toBe(200);
  });

  it("picks tiers by the spec thresholds", () => {
    expect(getScalarSizeTier(160, 120).size).toBe(200);
    expect(getScalarSizeTier(320, 160).size).toBe(300);
    expect(getScalarSizeTier(400, 200).size).toBe(400);
    expect(getScalarSizeTier(500, 240).size).toBe(500);
    expect(getScalarSizeTier(600, 320).size).toBe(600);
  });

  it("distinguishes short wide cards from the smallest cards", () => {
    expect(getScalarSizeTier(119, 82).size).toBe(100);
    expect(getScalarSizeTier(120, 63).size).toBe(100);
    expect(getScalarSizeTier(120, 64).size).toBe(150);
    expect(getScalarSizeTier(800, 82).size).toBe(150);
    expect(getScalarSizeTier(160, 119).size).toBe(150);
    expect(getScalarSizeTier(160, 120).size).toBe(200);
  });
});

describe("getScalarValueFontSize", () => {
  const fontSize = 32;
  const minFontSize = getScalarSizeTier(0, 0).valueFontSize;

  it("keeps the font size when the value fits the width", () => {
    expect(getScalarValueFontSize("a@b.com", 1000, fontSize)).toBe(fontSize);
  });

  it("shrinks the font size for a long value", () => {
    const fittedFontSize = getScalarValueFontSize(
      "borer-hudson@yahoo.com",
      300,
      fontSize,
    );

    expect(fittedFontSize).toBeLessThan(fontSize);
    expect(fittedFontSize).toBeGreaterThan(minFontSize);
  });

  it("does not shrink the font size below the smallest tier font size", () => {
    expect(getScalarValueFontSize("borer-hudson@yahoo.com", 50, fontSize)).toBe(
      minFontSize,
    );
  });

  it("keeps the font size for non-string values", () => {
    expect(getScalarValueFontSize(null, 10, fontSize)).toBe(fontSize);
  });
});

describe("getScalarValueHeight", () => {
  it.each([
    { theme: undefined, expected: 40 },
    { theme: { fontSize: 24 }, expected: 30 },
    { theme: { fontSize: "60px" }, expected: 60 },
    { theme: { fontSize: "2rem" }, expected: 40 },
    { theme: { fontSize: "24px", lineHeight: "30px" }, expected: 30 },
    { theme: { fontSize: "24px", lineHeight: "1.5rem" }, expected: 30 },
    { theme: { fontSize: "24px", lineHeight: "1.5em" }, expected: 36 },
    { theme: { fontSize: "24px", lineHeight: "1.5" }, expected: 36 },
  ])(
    "is $expected px with a 20px root font and the theme $theme",
    ({ theme, expected }) => {
      const tier = getScalarSizeTier(160, 120);
      expect(getScalarValueHeight(tier, 1.25, theme)).toBe(expected);
    },
  );
});

describe("getComparisonListShift", () => {
  const TITLE_HEIGHT = 17.08;
  const ROW_HEIGHT = 13.8;
  const ROW_GAP = 8;

  interface SetupOpts {
    width?: number;
    height: number;
    comparisonCount?: number;
    tier?: ScalarSizeTier;
    hasTitle?: boolean;
    rootFontScale?: number;
    valueWidth?: number;
    symbolWidth?: number;
    hasFilterButton?: boolean;
    valueHeight?: number;
  }

  const setup = ({
    width = 200,
    height,
    comparisonCount = 3,
    tier = getScalarSizeTier(width, height),
    hasTitle = true,
    rootFontScale = 1,
    valueWidth = 60,
    symbolWidth = 0,
    hasFilterButton = false,
    valueHeight = tier.valueFontSize * rootFontScale,
  }: SetupOpts) =>
    getComparisonListShift({
      tier,
      rootFontScale,
      width,
      height,
      valueWidth,
      symbolWidth,
      hasFilterButton,
      valueHeight,
      hasTitle,
      comparisonCount,
    });

  // the space above the value and below the list of three comparisons
  const getMargins = (
    options: Pick<SetupOpts, "width" | "valueWidth"> & { height: number },
  ) => {
    const { width = 200, height } = options;
    const tier = getScalarSizeTier(width, height);
    const shift = checkNotNull(setup(options));
    const contentHeight =
      tier.valueFontSize + tier.valueTitleGap + TITLE_HEIGHT;
    const listHeight = tier.comparisonGap + 3 * ROW_HEIGHT + 2 * ROW_GAP;
    const centeredMargin = (height - contentHeight) / 2;

    return {
      shift,
      top: centeredMargin - shift,
      bottom: centeredMargin + shift - listHeight,
    };
  };

  it.each([
    { size: 200, options: { comparisonCount: 2 }, minHeight: 119 },
    { size: 200, options: { comparisonCount: 3 }, minHeight: 141 },
    { size: 300, options: { comparisonCount: 2 }, minHeight: 133 },
    { size: 300, options: { comparisonCount: 3 }, minHeight: 155 },
    { size: 400, options: { comparisonCount: 2 }, minHeight: 141 },
    { size: 400, options: { comparisonCount: 3 }, minHeight: 163 },
    { size: 500, options: { comparisonCount: 2 }, minHeight: 161 },
    { size: 500, options: { comparisonCount: 3 }, minHeight: 183 },
    { size: 600, options: { comparisonCount: 2 }, minHeight: 177 },
    { size: 600, options: { comparisonCount: 3 }, minHeight: 199 },
    { size: 200, options: { hasTitle: false }, minHeight: 112 },
    { size: 200, options: { rootFontScale: 1.25 }, minHeight: 176 },
    { size: 200, options: { valueHeight: 60 }, minHeight: 169 },
    // menu: 16px offset + 24px button from the right, 12px + 16px from the top
    { size: 200, options: { width: 200, valueWidth: 120 }, minHeight: 141 },
    { size: 200, options: { width: 200, valueWidth: 121 }, minHeight: 161 },
    // the trend symbol left of the value can reach a filter button of up to
    // 42px, but there is nothing to reach in that corner without filters
    {
      size: 200,
      options: { width: 200, valueWidth: 80, symbolWidth: 30 },
      minHeight: 141,
    },
    {
      size: 200,
      options: {
        width: 200,
        valueWidth: 80,
        symbolWidth: 2,
        hasFilterButton: true,
      },
      minHeight: 141,
    },
    {
      size: 200,
      options: {
        width: 200,
        valueWidth: 80,
        symbolWidth: 3,
        hasFilterButton: true,
      },
      minHeight: 161,
    },
  ])(
    "fits the list on a size-$size card with $options from $minHeight px",
    ({ size, options, minHeight }) => {
      const tier = checkNotNull(
        SCALAR_SIZE_TIERS.find((tier) => tier.size === size),
      );
      const cardOptions = { tier, width: tier.minWidth, ...options };

      expect(setup({ ...cardOptions, height: minHeight })).not.toBeNull();
      expect(setup({ ...cardOptions, height: minHeight - 1 })).toBeNull();
    },
  );

  it.each([
    { card: { width: 200, height: 141 }, top: 8.26, bottom: 8.26 },
    { card: { width: 365, height: 165 }, top: 13.26, bottom: 13.26 },
    { card: { width: 365, height: 195 }, top: 32.52, bottom: 24 },
    // a value that reaches the menu button stays below it
    {
      card: { width: 200, height: 170, valueWidth: 121 },
      top: 28,
      bottom: 17.52,
    },
  ])(
    "leaves $top px above and $bottom px below on the card $card",
    ({ card, top, bottom }) => {
      const margins = getMargins(card);

      expect(margins.top).toBeCloseTo(top);
      expect(margins.bottom).toBeCloseTo(bottom);
    },
  );

  it.each([
    { width: 160, height: 240 },
    { width: 320, height: 256 },
    { width: 400, height: 264 },
    { width: 500, height: 288 },
    { width: 600, height: 320 },
  ])("keeps the content of a $width x $height card centered", (card) => {
    expect(setup(card)).toBe(0);
  });

  it.each([
    { valueWidth: 60, minHeight: 141 },
    { valueWidth: 121, minHeight: 161 },
  ])(
    "moves a $valueWidth px wide value without jumps as the card grows",
    ({ valueWidth, minHeight }) => {
      const margins = _.range(minHeight, 401).map((height) =>
        getMargins({ height, valueWidth }),
      );

      margins.slice(1).forEach(({ shift, bottom }, index) => {
        const previous = margins[index];
        expect(Math.abs(shift - previous.shift)).toBeLessThanOrEqual(1);
        expect(bottom).toBeGreaterThanOrEqual(previous.bottom - 1e-9);
      });
    },
  );
});
