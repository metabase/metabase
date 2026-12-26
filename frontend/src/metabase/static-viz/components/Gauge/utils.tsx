import type { PieArcDatum } from "@visx/shape/lib/shapes/Pie";
import Color from "color";

import type { NumberFormatOptions } from "metabase/static-viz/lib/numbers";
import { STATIC_VIZ_GOAL_SOURCE_RESULTS } from "metabase/static-viz/lib/resolve-goal-settings";
import { measureTextWidth } from "metabase/static-viz/lib/text";
import type { ColorGetter } from "metabase/ui/colors/types";
import { resolveColorFromCssVariable } from "metabase/ui/utils/colors";
import { isNotNull } from "metabase/utils/types";
import {
  type GoalData,
  type ResolvedGoalSegment,
  resolveOpenEndedGoalSegments,
} from "metabase/viz-core";
import type { GoalSegment } from "metabase-types/api";

import {
  BASE_FONT_SIZE,
  DISTANCE_TO_MIDDLE_LABEL_ANCHOR,
  GAUGE_ARC_ANGLE,
  GAUGE_OUTER_RADIUS,
  SEGMENT_LABEL_ANCHOR_THRESHOLD_ANGLE,
  SEGMENT_LABEL_FONT_SIZE,
  SEGMENT_LABEL_MARGIN,
  START_ANGLE,
  VALUE_MARGIN,
} from "./constants";
import type { GaugeLabelData, Position, TextAnchor } from "./types";

export function populateDefaultColumnSettings(
  columnSettings?: NumberFormatOptions,
): NumberFormatOptions {
  // This is needed because we don't store settings in the database
  // but we calculate settings on the fly and has certain defaults.
  // e.g. https://github.com/metabase/metabase/blob/f7572fa46007ca596247129f1ee26a2f7cb89815/frontend/src/metabase/visualizations/lib/settings/column.js#L315

  // TODO: Remove the the hard-coded default value and possibly use value from https://github.com/metabase/metabase/blob/f7572fa46007ca596247129f1ee26a2f7cb89815/frontend/src/metabase/visualizations/lib/settings.js#L34
  return { currency: "USD", currency_style: "symbol", ...columnSettings };
}

export function limit(value: number, min: number, max: number) {
  return Math.min(Math.max(value, min), max);
}

export function calculateRelativeValueAngle(
  value: number,
  minValue: number,
  maxValue: number,
) {
  // like the interactive gauge's d3 scale, a range with no width puts every value in the middle
  if (maxValue === minValue) {
    return GAUGE_ARC_ANGLE / 2;
  }

  // halving each operand keeps the width finite for every pair of finite bounds
  return (
    ((value / 2 - minValue / 2) / (maxValue / 2 - minValue / 2)) *
    GAUGE_ARC_ANGLE
  );
}

export function getCirclePositionInSvgCoordinate(
  radius: number,
  angleRadian: number,
): Position {
  return [Math.sin(angleRadian) * radius, -Math.cos(angleRadian) * radius];
}

export function calculateValueFontSize(displayValue: string, maxWidth: number) {
  let dynamicValueFontSize = BASE_FONT_SIZE;
  while (
    measureTextWidth(displayValue, dynamicValueFontSize) >
    2 * (maxWidth - VALUE_MARGIN)
  ) {
    dynamicValueFontSize -= 1;
  }
  return dynamicValueFontSize;
}

export function calculateSegmentLabelPosition(angle: number): Position {
  return getCirclePositionInSvgCoordinate(
    GAUGE_OUTER_RADIUS + SEGMENT_LABEL_MARGIN + DISTANCE_TO_MIDDLE_LABEL_ANCHOR,
    angle,
  );
}

export function calculateSegmentLabelTextAnchor(angle: number): TextAnchor {
  if (
    isBetweenAngle(angle, START_ANGLE, -SEGMENT_LABEL_ANCHOR_THRESHOLD_ANGLE)
  ) {
    return "end";
  }

  if (
    isBetweenAngle(
      angle,
      -SEGMENT_LABEL_ANCHOR_THRESHOLD_ANGLE,
      SEGMENT_LABEL_ANCHOR_THRESHOLD_ANGLE,
    )
  ) {
    return "middle";
  }

  return "start";
}

export function calculateChartScale(gaugeLabels: GaugeLabelData[]) {
  const gaugeLabelDimensions = gaugeLabels.map((gaugeLabel) => {
    const labelWidth = measureTextWidth(
      gaugeLabel.value,
      SEGMENT_LABEL_FONT_SIZE,
    );

    return {
      left:
        gaugeLabel.position[0] -
        calculateLeftXOffset(gaugeLabel.textAnchor, labelWidth),
      right:
        gaugeLabel.position[0] +
        (labelWidth - calculateLeftXOffset(gaugeLabel.textAnchor, labelWidth)),
    };
  });

  const maxLabelDistanceFromCenter = gaugeLabelDimensions.reduce(
    (currentMaxLabelDistanceFromCenter, gaugeLabelDimension) => {
      return Math.max(
        Math.abs(gaugeLabelDimension.left),
        Math.abs(gaugeLabelDimension.right),
        currentMaxLabelDistanceFromCenter,
      );
    },
    0,
  );

  return Math.min(1, GAUGE_OUTER_RADIUS / maxLabelDistanceFromCenter);
}

function calculateLeftXOffset(textAnchor: TextAnchor, labelWidth: number) {
  switch (textAnchor) {
    case "start":
      return 0;
    case "end":
      return labelWidth;
    case "middle":
      return labelWidth / 2;
    default:
      return 0;
  }
}

export function gaugeAccessor(segment: ResolvedGoalSegment) {
  return segment.max - segment.min;
}

export function gaugeSorter(
  thisSegment: ResolvedGoalSegment,
  thatSegment: ResolvedGoalSegment,
) {
  // a containing segment goes first so the segments nested in it are drawn on top
  return thisSegment.min - thatSegment.min || thatSegment.max - thisSegment.max;
}

// a bound that is unset or can't resolve runs the segment to that end of the gauge
export function resolveGaugeSegments(
  data: GoalData,
  segments: GoalSegment[] | undefined,
  getColor: ColorGetter,
): ResolvedGoalSegment[] {
  const openEndedSegments = resolveOpenEndedGoalSegments(
    data,
    STATIC_VIZ_GOAL_SOURCE_RESULTS,
    segments,
    getColor,
  );
  const bounds = openEndedSegments
    .flatMap((segment) => [segment.min, segment.max])
    .filter(isNotNull);
  const start = Math.min(...bounds);
  const end = Math.max(...bounds);

  return openEndedSegments.map((segment) => ({
    ...segment,
    min: segment.min ?? start,
    max: segment.max ?? end,
  }));
}

export function colorGetter(
  pieArcDatum: PieArcDatum<ResolvedGoalSegment>,
  getColor: ColorGetter,
) {
  // Convert to hex due to Apache Batik limitations (SVG renderer for static viz)
  // Also resolve CSS variables to their hex values since they can't be parsed
  // in the static viz context.
  const resolvedColor = resolveColorFromCssVariable(
    pieArcDatum.data.color,
    getColor,
  );
  return Color(resolvedColor).hex();
}

/**
 * A reducer to remove duplicate elements from a list
 */
export function removeDuplicateElements(
  uniqueList: number[],
  element: number,
): number[] {
  if (uniqueList.includes(element)) {
    return uniqueList;
  }

  return uniqueList.concat(element);
}

const CIRCLE_ANGLE = 2 * Math.PI;
function isBetweenAngle(
  angle: number,
  fromAngle: number,
  toAngle: number,
): boolean {
  const normalizedAngle = normalizeAngle(angle);
  const normalizedFromAngle = normalizeAngle(fromAngle);
  const normalizedToAngle = normalizeAngle(toAngle);
  if (normalizedFromAngle > normalizedToAngle) {
    return (
      normalizedAngle >= normalizedFromAngle ||
      normalizedAngle <= normalizedToAngle
    );
  }

  return (
    normalizedAngle >= normalizedFromAngle &&
    normalizedAngle <= normalizedToAngle
  );
}

/**
 * @returns angle in positive radian
 */
function normalizeAngle(angle: number) {
  return (angle + CIRCLE_ANGLE) % CIRCLE_ANGLE;
}
