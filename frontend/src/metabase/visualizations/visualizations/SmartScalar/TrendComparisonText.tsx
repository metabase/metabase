import { Text } from "metabase/ui";
import { estimateScalarValueWidth } from "metabase/visualizations/lib/scalar_utils";
import type { ColumnSettings } from "metabase-types/api";

import {
  type ComparisonDisplay,
  type ComparisonResult,
  type SmartScalarDisplayValue,
  getComparisonDisplay,
} from "./compute";
import { TEXT_SPACING } from "./constants";

export const COMPARISON_TEXT_GAPS = { sm: TEXT_SPACING, lg: 6 } as const;

export type TrendComparisonTextSize = keyof typeof COMPARISON_TEXT_GAPS;

const COMPARISON_TEXT_FONT_SIZES = {
  sm: 12,
  lg: 17,
} satisfies Record<TrendComparisonTextSize, number>;

interface FittedComparisonDisplayOpts {
  comparison: ComparisonResult;
  formatOptions: ColumnSettings;
  maxWidth?: number;
  size?: TrendComparisonTextSize;
  getText: (display: ComparisonDisplay) => string;
}

export function getFittedComparisonDisplay({
  comparison,
  formatOptions,
  maxWidth,
  size = "sm",
  getText,
}: FittedComparisonDisplayOpts): ComparisonDisplay {
  const display = getComparisonDisplay(comparison, formatOptions);
  const fits =
    maxWidth == null ||
    estimateScalarValueWidth(
      getText(display),
      COMPARISON_TEXT_FONT_SIZES[size],
    ) <= maxWidth;

  return fits
    ? display
    : getComparisonDisplay(comparison, { ...formatOptions, compact: true });
}

function getChangeSummary(
  { comparisonDescStr, comparisonDescShortStr }: ComparisonResult,
  { isChanged, signedPercent }: ComparisonDisplay,
) {
  const changeDesc = isChanged
    ? (comparisonDescShortStr ?? comparisonDescStr)
    : comparisonDescStr;
  return [signedPercent, changeDesc].filter(Boolean).join(" ");
}

interface TrendComparisonTextProps {
  comparison: ComparisonResult;
  date: SmartScalarDisplayValue;
  formatOptions: ColumnSettings;
  size?: TrendComparisonTextSize;
  percentOnly?: boolean;
  maxWidth?: number;
}

export function TrendComparisonText({
  comparison,
  date,
  formatOptions,
  size = "sm",
  percentOnly = false,
  maxWidth,
}: TrendComparisonTextProps) {
  const display = getFittedComparisonDisplay({
    comparison,
    formatOptions,
    maxWidth,
    size,
    getText: (display) =>
      `${date}, ${getChangeSummary(comparison, display)} (${display.valueDisplay})`,
  });
  const { isChanged, signedPercent, valueDisplay, sentimentColor } = display;

  const changeColor = sentimentColor ?? "text-secondary";

  if (percentOnly) {
    return (
      <Text component="span" fz={size} lh={size} c={changeColor}>
        {signedPercent}
      </Text>
    );
  }

  const changeText = getChangeSummary(comparison, display);
  const hasDate = date != null && date !== "";
  const hasValue = valueDisplay != null && valueDisplay !== "";

  return (
    <>
      {hasDate && (
        <Text
          component="span"
          fz={size}
          lh={size}
          c="text-secondary"
          mr={COMPARISON_TEXT_GAPS[size]}
        >
          <span data-testid="scalar-period">{date}</span>
          {","}
        </Text>
      )}
      <Text component="span" fz={size} lh={size} c={changeColor}>
        {changeText}
      </Text>
      {hasValue && (
        <Text component="span" fz={size} lh={size} c={changeColor}>
          {isChanged ? <> ({valueDisplay})</> : <> {valueDisplay}</>}
        </Text>
      )}
    </>
  );
}
