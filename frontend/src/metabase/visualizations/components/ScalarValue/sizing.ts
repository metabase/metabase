import type { ReactNode } from "react";

import type { MantineThemeOther } from "metabase/ui";
import { estimateScalarValueWidth } from "metabase/visualizations/lib/scalar_utils";
import { getSizeInPx } from "metabase/viz-core";

type NumberValueTheme = NonNullable<MantineThemeOther["number"]>["value"];

export interface ScalarSizeTier {
  size: 100 | 150 | 200 | 300 | 400 | 500 | 600;
  minWidth: number;
  minHeight: number;
  xPadding: number;
  valueFontSize: number;
  valueTitleGap: number;
  symbolSize: number;
  symbolGap: number;
  comparisonGap: number;
  menuOffset: { top: number; right: number };
  skeleton: { valueWidth: number; valueHeight: number; titleWidth: number };
}

const SMALL_MENU_OFFSET = { top: 12, right: 16 };
const LARGE_MENU_OFFSET = { top: 22, right: 24 };
// DashCardMenuButton size; the card-level filter button sits in the opposite
// corner and gets wider with the count of active filters (42px fits two digits)
const MENU_BUTTON_SIZE = { width: 24, height: 16 };
const FILTER_BUTTON_MAX_WIDTH = 42;

// theme fontSizes × lineHeights: "md" title, "sm" comparison rows
const TITLE_HEIGHT = 14 * 1.22;
const COMPARISON_ROW_HEIGHT = 12 * 1.15;
export const COMPARISON_ROW_GAP = 8;
const CARD_EDGE_MARGIN = 8;
const COMPARISON_LIST_BOTTOM_MARGIN = 24;

// Largest tier first; both measured dimensions must fit.
// Values come from the "Charts visual improvements" Figma specs (nodes 314-478 and 915-2038);
// skeleton pill sizes come from the loading states spec (node 431-1518).
export const SCALAR_SIZE_TIERS: readonly ScalarSizeTier[] = [
  {
    size: 600,
    minWidth: 600,
    minHeight: 320,
    xPadding: 48,
    valueFontSize: 64,
    valueTitleGap: 32,
    symbolSize: 24,
    symbolGap: 20,
    comparisonGap: 12,
    menuOffset: LARGE_MENU_OFFSET,
    skeleton: { valueWidth: 200, valueHeight: 32, titleWidth: 256 },
  },
  {
    size: 500,
    minWidth: 500,
    minHeight: 240,
    xPadding: 40,
    valueFontSize: 56,
    valueTitleGap: 24,
    symbolSize: 20,
    symbolGap: 16,
    comparisonGap: 12,
    menuOffset: LARGE_MENU_OFFSET,
    skeleton: { valueWidth: 160, valueHeight: 32, titleWidth: 256 },
  },
  {
    size: 400,
    minWidth: 400,
    minHeight: 200,
    xPadding: 32,
    valueFontSize: 48,
    valueTitleGap: 16,
    symbolSize: 20,
    symbolGap: 16,
    comparisonGap: 8,
    menuOffset: LARGE_MENU_OFFSET,
    skeleton: { valueWidth: 96, valueHeight: 32, titleWidth: 128 },
  },
  {
    size: 300,
    minWidth: 320,
    minHeight: 160,
    xPadding: 24,
    valueFontSize: 40,
    valueTitleGap: 16,
    symbolSize: 16,
    symbolGap: 12,
    comparisonGap: 8,
    menuOffset: SMALL_MENU_OFFSET,
    skeleton: { valueWidth: 72, valueHeight: 24, titleWidth: 128 },
  },
  {
    size: 200,
    minWidth: 160,
    minHeight: 120,
    xPadding: 24,
    valueFontSize: 32,
    valueTitleGap: 12,
    symbolSize: 16,
    symbolGap: 8,
    comparisonGap: 6,
    menuOffset: SMALL_MENU_OFFSET,
    skeleton: { valueWidth: 72, valueHeight: 24, titleWidth: 128 },
  },
  {
    size: 150,
    minWidth: 120,
    minHeight: 64,
    xPadding: 8,
    valueFontSize: 21,
    valueTitleGap: 8,
    symbolSize: 12,
    symbolGap: 6,
    comparisonGap: 6,
    menuOffset: SMALL_MENU_OFFSET,
    skeleton: { valueWidth: 40, valueHeight: 21, titleWidth: 72 },
  },
  {
    size: 100,
    minWidth: 0,
    minHeight: 0,
    xPadding: 8,
    valueFontSize: 17,
    valueTitleGap: 6,
    symbolSize: 12,
    symbolGap: 6,
    comparisonGap: 6,
    menuOffset: SMALL_MENU_OFFSET,
    skeleton: { valueWidth: 40, valueHeight: 17, titleWidth: 128 },
  },
];

export const getScalarSizeTier = (
  width: number,
  height: number,
): ScalarSizeTier => {
  const tier = SCALAR_SIZE_TIERS.find(
    (tier) => width >= tier.minWidth && height >= tier.minHeight,
  );
  return tier ?? SCALAR_SIZE_TIERS[SCALAR_SIZE_TIERS.length - 1];
};

export const getScalarValueFontSize = (
  displayValue: ReactNode,
  width: number,
  fontSize: number,
) => {
  if (typeof displayValue !== "string") {
    return fontSize;
  }
  const valueWidth = estimateScalarValueWidth(displayValue, fontSize);
  if (valueWidth <= width) {
    return fontSize;
  }
  const fittedFontSize = Math.floor((fontSize * width) / valueWidth);
  const minTier = getScalarSizeTier(0, 0);
  return Math.max(minTier.valueFontSize, fittedFontSize);
};

/** The height in pixels of the value, which an embedding theme can override. */
export const getScalarValueHeight = (
  tier: ScalarSizeTier,
  rootFontScale: number,
  { fontSize, lineHeight = "1" }: NumberValueTheme = {},
) => {
  const rootFontSize = 16 * rootFontScale;
  const fontSizePx =
    typeof fontSize === "number"
      ? fontSize * rootFontScale
      : (getSizeInPx(fontSize, rootFontSize) ??
        tier.valueFontSize * rootFontScale);
  const emSize = lineHeight.endsWith("rem") ? rootFontSize : fontSizePx;

  return (
    getSizeInPx(lineHeight, emSize) ?? (Number(lineHeight) || 1) * fontSizePx
  );
};

interface ComparisonListShiftOptions {
  tier: ScalarSizeTier;
  rootFontScale: number;
  width: number;
  height: number;
  valueWidth: number;
  /** Width of the trend symbol and its gap, left of the centered value. */
  symbolWidth?: number;
  hasFilterButton?: boolean;
  valueHeight: number;
  hasTitle: boolean;
  comparisonCount: number;
}

/**
 * How many pixels the centered value and title move up so that the list of every
 * comparison under them keeps a margin to the bottom of the card, or `null` when
 * the card is too short for the list.
 */
export const getComparisonListShift = ({
  tier,
  rootFontScale,
  width,
  height,
  valueWidth,
  symbolWidth = 0,
  hasFilterButton = false,
  valueHeight,
  hasTitle,
  comparisonCount,
}: ComparisonListShiftOptions): number | null => {
  const titleHeight = hasTitle
    ? (tier.valueTitleGap + TITLE_HEIGHT) * rootFontScale
    : 0;
  const listHeight =
    (tier.comparisonGap +
      comparisonCount * (COMPARISON_ROW_HEIGHT + COMPARISON_ROW_GAP) -
      COMPARISON_ROW_GAP) *
    rootFontScale;
  const freeHeight = height - valueHeight - titleHeight - listHeight;

  // a value wide enough to reach the menu button, or with its symbol the filter
  // button, has to stay below them
  const sideSpace = (width - valueWidth) / 2;
  const isUnderButtons =
    sideSpace <
      (tier.menuOffset.right + MENU_BUTTON_SIZE.width) * rootFontScale ||
    (hasFilterButton &&
      sideSpace - symbolWidth <
        (tier.menuOffset.right + FILTER_BUTTON_MAX_WIDTH) * rootFontScale);
  const minTopMargin =
    (isUnderButtons
      ? tier.menuOffset.top + MENU_BUTTON_SIZE.height
      : CARD_EDGE_MARGIN) * rootFontScale;
  if (freeHeight < minTopMargin + CARD_EDGE_MARGIN * rootFontScale) {
    return null;
  }

  const bottomMargin = Math.min(
    COMPARISON_LIST_BOTTOM_MARGIN * rootFontScale,
    freeHeight / 2,
    freeHeight - minTopMargin,
  );
  const centeredBottomMargin = (freeHeight - listHeight) / 2;
  return Math.max(bottomMargin - centeredBottomMargin, 0);
};
