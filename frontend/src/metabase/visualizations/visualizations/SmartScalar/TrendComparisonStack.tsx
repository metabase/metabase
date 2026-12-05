import { Ellipsified, Stack, Text } from "metabase/ui";
import type { ColumnSettings } from "metabase-types/api";

import {
  COMPARISON_PANEL_TOOLTIP_PROPS,
  TrendComparisonPanel,
} from "./TrendComparisonPanel";
import {
  TrendComparisonText,
  getFittedComparisonDisplay,
} from "./TrendComparisonText";
import type { ComparisonResult, Trend } from "./compute";
import { TEXT_SPACING } from "./constants";
import { getChangeText } from "./utils";

const ROW_GAP = 8;

interface SecondaryComparisonLineProps {
  comparison: ComparisonResult;
  formatOptions: ColumnSettings;
  maxWidth?: number;
}

function SecondaryComparisonLine({
  comparison,
  formatOptions,
  maxWidth,
}: SecondaryComparisonLineProps) {
  const display = getFittedComparisonDisplay({
    comparison,
    formatOptions,
    maxWidth,
    getText: (display) =>
      `${comparison.comparisonDescStr}, ${getChangeText(display)}`,
  });

  return (
    <>
      <Text
        component="span"
        fz="sm"
        lh="sm"
        c="text-secondary"
        mr={TEXT_SPACING}
      >
        {comparison.comparisonDescStr}
        {","}
      </Text>
      <Text
        component="span"
        fz="sm"
        lh="sm"
        c={display.sentimentColor ?? "text-primary"}
      >
        {getChangeText(display)}
      </Text>
    </>
  );
}

interface TrendComparisonStackProps {
  trend: Trend;
  formatOptions: ColumnSettings;
  maxWidth?: number;
}

export function TrendComparisonStack({
  trend,
  formatOptions,
  maxWidth,
}: TrendComparisonStackProps) {
  const { comparisons, display } = trend;

  return (
    <Stack
      gap={ROW_GAP}
      align="center"
      maw="100%"
      data-testid="scalar-comparison-list"
    >
      {comparisons.map((comparison, index) => (
        <Ellipsified
          key={index}
          fz="sm"
          lh="sm"
          ta="center"
          maw="100%"
          tooltip={
            <TrendComparisonPanel
              comparisons={comparisons}
              formatOptions={formatOptions}
            />
          }
          tooltipProps={COMPARISON_PANEL_TOOLTIP_PROPS}
          data-testid="scalar-previous-value"
        >
          {index === 0 ? (
            <TrendComparisonText
              comparison={comparison}
              date={display.date}
              formatOptions={formatOptions}
              maxWidth={maxWidth}
            />
          ) : (
            <SecondaryComparisonLine
              comparison={comparison}
              formatOptions={formatOptions}
              maxWidth={maxWidth}
            />
          )}
        </Ellipsified>
      ))}
    </Stack>
  );
}
