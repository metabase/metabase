/* eslint-disable boundaries/element-types -- throwaway prototype: reads the real Metric Explorer's series. */
import { useMetricsViewerContext } from "metabase/metrics-viewer/context";
import { FixedSizeIcon, Group, Stack, Text } from "metabase/ui";
import { formatValue } from "metabase/value-formatting";
import type { DatasetColumn, RowValue } from "metabase-types/api";

/**
 * The big number above the chart, in the metric tree sidebar's style: the latest period shown and its
 * change against the one before, or, for a category breakout, the biggest category and its share.
 */
/** `isInline`: beside a button, no space above. */
export function HeadlineValue({
  isInline = false,
  withoutChange = false,
}: {
  isInline?: boolean;
  /** V9: only the number and its period. */
  withoutChange?: boolean;
}) {
  const { series } = useMetricsViewerContext();
  const data = series[0]?.data;
  if (!data || data.rows.length === 0 || data.cols.length < 2) {
    return null;
  }

  const [dimensionCol, metricCol] = data.cols;
  const rows = data.rows.filter((row) => typeof row[1] === "number");
  if (rows.length === 0) {
    return null;
  }
  const isTemporal = dimensionCol.unit != null;

  if (isTemporal) {
    const current = rows[rows.length - 1];
    const previous = rows.length > 1 ? rows[rows.length - 2] : null;
    return (
      <Headline
        isInline={isInline}
        value={format(current[1], metricCol)}
        label={format(current[0], dimensionCol)}
        change={
          !withoutChange &&
          previous && (
            <Change
              current={Number(current[1])}
              previous={Number(previous[1])}
              metricCol={metricCol}
              note={`vs. ${format(previous[0], dimensionCol)}`}
            />
          )
        }
      />
    );
  }

  const top = rows.reduce((max, row) =>
    Number(row[1]) > Number(max[1]) ? row : max,
  );
  const total = rows.reduce((sum, row) => sum + Number(row[1]), 0);
  return (
    <Headline
      isInline={isInline}
      value={format(top[1], metricCol)}
      label={format(top[0], dimensionCol)}
      change={
        !withoutChange &&
        total !== 0 && (
          <Text fz="sm" c="text-secondary">
            {`${((Number(top[1]) / total) * 100).toFixed(1)}% of ${format(total, metricCol)} total`}
          </Text>
        )
      }
    />
  );
}

function Headline({
  isInline,
  value,
  label,
  change,
}: {
  isInline: boolean;
  value: string;
  label: string;
  change: React.ReactNode;
}) {
  return (
    <Stack gap={4} pt={isInline ? 0 : "lg"}>
      <Group gap="sm" align="baseline">
        <Text fz={32} fw={700} lh={1.1}>
          {value}
        </Text>
        <Text fz="md" c="text-secondary">
          {label}
        </Text>
      </Group>
      {change}
    </Stack>
  );
}

function Change({
  current,
  previous,
  metricCol,
  note,
}: {
  current: number;
  previous: number;
  metricCol: DatasetColumn;
  note: string;
}) {
  const delta = current - previous;
  const pct = previous !== 0 ? Math.abs(delta / previous) * 100 : null;
  const sign = delta >= 0 ? "+" : "–";
  return (
    <Group gap={4} wrap="nowrap">
      <Group
        gap={4}
        wrap="nowrap"
        c={delta >= 0 ? "feedback-positive" : "feedback-negative"}
      >
        <FixedSizeIcon
          name={delta >= 0 ? "arrow_up" : "arrow_down"}
          size={12}
        />
        <Text fz="sm" c="inherit">
          {pct != null && `${pct.toFixed(1)}% `}({sign}
          {format(Math.abs(delta), metricCol)})
        </Text>
      </Group>
      <Text fz="sm" c="text-secondary">
        {note}
      </Text>
    </Group>
  );
}

function format(value: RowValue, column: DatasetColumn): string {
  return String(formatValue(value, { column, compact: true }));
}
