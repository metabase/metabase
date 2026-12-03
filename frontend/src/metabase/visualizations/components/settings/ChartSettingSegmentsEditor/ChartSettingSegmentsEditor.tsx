import Color from "color";
import { useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { Button, Icon, Stack, Text } from "metabase/ui";
import { color } from "metabase/ui/colors";
import { getAccentColors } from "metabase/ui/colors/groups";
import type { ChartSettingSegmentsEditorProps } from "metabase/viz-core";
import { getGoalSegmentBounds, getGoalSources } from "metabase/viz-core";
import type { GoalSegment } from "metabase-types/api";

import { SegmentEditor } from "./SegmentEditor";

type KeyedSegment = {
  key: number;
  segment: GoalSegment;
  requested?: GoalSegment;
};

type SegmentIdentity = {
  source: GoalSegment[];
  rows: KeyedSegment[];
  nextKey: number;
};

function reconcileSegments(
  source: GoalSegment[],
  previous?: SegmentIdentity,
): SegmentIdentity {
  let nextKey = previous?.nextKey ?? 0;
  const unmatched = new Set(previous?.rows);
  const rows = source.map((segment) => {
    const candidates = Array.from(unmatched);
    const existing =
      candidates.find(
        (row) => row.segment === segment || row.requested === segment,
      ) ??
      candidates.find(
        (row) =>
          _.isEqual(row.segment, segment) || _.isEqual(row.requested, segment),
      );
    if (!existing) {
      return { segment, key: nextKey++ };
    }
    unmatched.delete(existing);
    return { segment, key: existing.key };
  });
  return { source, rows, nextKey };
}

export const ChartSettingSegmentsEditor = ({
  data,
  display,
  formatOptions,
  value: segments,
  onChange,
  canRemoveAll = false,
}: ChartSettingSegmentsEditorProps) => {
  const [identity, setIdentity] = useState(() => reconcileSegments(segments));
  if (identity.source !== segments) {
    setIdentity(reconcileSegments(segments, identity));
  }

  const updateSegment = (index: number, changes: Partial<GoalSegment>) => {
    const { key, segment } = identity.rows[index];
    const requested = { ...segment, ...changes };
    setIdentity((current) => ({
      ...current,
      rows: current.rows.map((row) =>
        row.key === key ? { ...row, requested } : row,
      ),
    }));
    onChange([
      ...segments.slice(0, index),
      requested,
      ...segments.slice(index + 1),
    ]);
  };

  const canRemove = segments.length > 1 || canRemoveAll;
  const colors = getColorPalette();

  const goalSources = getGoalSources(getGoalSegmentBounds(segments));

  return (
    <Stack gap="lg">
      {segments.length > 0 ? (
        <Stack gap="lg">
          {identity.rows.map(({ key, segment }, index) => (
            <SegmentEditor
              key={key}
              canRemove={canRemove}
              colors={colors}
              data={data}
              display={display}
              formatOptions={formatOptions}
              goalSources={goalSources}
              index={index}
              segment={segment}
              onChange={(changes) => updateSegment(index, changes)}
              onRemove={() => {
                onChange(
                  segments.filter(
                    (_value, segmentIndex) => segmentIndex !== index,
                  ),
                );
              }}
            />
          ))}
        </Stack>
      ) : (
        <Text
          ta="center"
          c="text-secondary"
          mt="2.5rem"
          mb="3rem"
          lh="1.25rem"
        >{t`Add color ranges to make this number change color depending on it's value`}</Text>
      )}

      <Button
        size="lg"
        leftSection={<Icon name="add" />}
        fullWidth
        variant="subtle"
        onClick={() => onChange(segments.concat(newSegment(segments)))}
      >
        {t`Add a range`}
      </Button>
    </Stack>
  );
};

export function getColorPalette() {
  return [
    ...getAccentColors(),
    Color(color("feedback-negative")).hex(),
    Color(color("feedback-warning")).hex(),
    Color(color("feedback-positive")).hex(),
  ];
}

function newSegment(segments: GoalSegment[]): GoalSegment {
  const palette = getColorPalette();
  const lastSegment = segments[segments.length - 1];
  const lastMax =
    typeof lastSegment?.max === "number" && Number.isFinite(lastSegment.max)
      ? lastSegment.max
      : null;
  const lastColorIndex = lastSegment
    ? _.findIndex(palette, (color) => color === lastSegment.color)
    : -1;
  const nextColor =
    lastColorIndex >= 0
      ? palette[(lastColorIndex + 1) % palette.length]
      : palette[0];

  return {
    min: lastMax !== null ? lastMax : 0,
    max: lastMax !== null ? lastMax * 2 : 1,
    color: nextColor,
    label: "",
  };
}
