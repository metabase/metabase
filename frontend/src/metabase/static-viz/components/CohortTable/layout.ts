import { match } from "ts-pattern";
import { t } from "ttag";

import { isNotNull } from "metabase/utils/types";
import type { DatetimeUnit } from "metabase-types/api";

export const FONT_SIZE = 12;
export const ROW_HEIGHT = 30;
export const GAP = 1;
export const PADDING = 4;
export const CELL_PADDING = 8;
export const PERIOD_CELL_PADDING = 6;
export const MIN_PERIOD_WIDTH = 44;
export const MAX_LABEL_WIDTH = 160;
export const MIN_LABEL_WIDTH = 64;
export const NOTE_HEIGHT = 28;
export const MIN_PERIODS_BESIDE_INITIAL_COUNT = 3;

// About as tall as the tallest small multiples image, which is the tallest
// image the backend already renders.
export const MAX_COHORTS = 150;

type ColumnsInput = {
  // Includes the cell's padding.
  labelWidth: number;
  // Null when the card hides the initial count.
  initialCountWidth: number | null;
  width: number;
};

type LayoutInput = ColumnsInput & {
  cohortCount: number;
  // By the count of shown cohorts, since fewer cohorts can have fewer periods.
  getPeriodWidths: (shownCohortCount: number) => readonly number[];
  height: number | undefined;
  fitWithinBounds: boolean;
};

const getTableHeight = (cohortCount: number, hasNote: boolean) =>
  PADDING * 2 +
  ROW_HEIGHT +
  cohortCount * (GAP + ROW_HEIGHT) +
  (hasNote ? NOTE_HEIGHT : 0);

// Every shown period gets one width. A period that isn't shown doesn't widen
// the ones that are. One period is shown even when it doesn't fit.
const fitPeriods = (widths: readonly number[], available: number) => {
  const widestSoFar = widths.reduce<number[]>(
    (widest, width) => [
      ...widest,
      Math.max(width, widest[widest.length - 1] ?? 0),
    ],
    [],
  );
  const getPeriodsWidth = (count: number, width: number) =>
    count * (width + GAP) - GAP;
  const firstCutIndex = widestSoFar.findIndex(
    (width, index) =>
      index > 0 && getPeriodsWidth(index + 1, width) > available,
  );
  const periodCount = firstCutIndex === -1 ? widths.length : firstCutIndex;
  const periodWidth = widestSoFar[periodCount - 1] ?? MIN_PERIOD_WIDTH;
  return {
    periodCount,
    periodWidth,
    isCut: periodCount < widths.length,
    fits:
      periodCount === 0 ||
      getPeriodsWidth(periodCount, periodWidth) <= available,
  };
};

// A narrow image gives its width to the periods: it drops the initial count,
// and then shortens the labels.
const fitColumns = (
  periodWidths: readonly number[],
  { labelWidth, initialCountWidth, width }: ColumnsInput,
) => {
  const innerWidth = width - PADDING * 2;
  if (initialCountWidth !== null) {
    const { fits, ...periods } = fitPeriods(
      periodWidths,
      innerWidth - labelWidth - GAP - initialCountWidth - GAP,
    );
    const hasEnoughPeriods =
      !periods.isCut || periods.periodCount >= MIN_PERIODS_BESIDE_INITIAL_COUNT;
    if (fits && hasEnoughPeriods) {
      return { ...periods, labelWidth, hasInitialCount: true };
    }
  }
  const { fits: _fits, ...periods } = fitPeriods(
    periodWidths,
    innerWidth - labelWidth - GAP,
  );
  return {
    ...periods,
    labelWidth: Math.max(
      Math.min(labelWidth, innerWidth - GAP - periods.periodWidth),
      MIN_LABEL_WIDTH,
    ),
    hasInitialCount: false,
  };
};

// Without `fitWithinBounds` the image grows with its cohorts, up to
// `MAX_COHORTS`. With it, `height` is the whole image, and only the cohorts
// that fit are drawn.
export const getCohortTableLayout = ({
  cohortCount,
  getPeriodWidths,
  height,
  fitWithinBounds,
  ...columnsInput
}: LayoutInput) => {
  const getLayout = (shownCohortCount: number) => {
    const { isCut, ...columns } = fitColumns(
      getPeriodWidths(shownCohortCount),
      columnsInput,
    );
    return {
      table: { cohortCount: shownCohortCount, ...columns },
      isCut: isCut || shownCohortCount < cohortCount,
    };
  };

  if (!fitWithinBounds || height === undefined) {
    const { table, isCut } = getLayout(Math.min(cohortCount, MAX_COHORTS));
    return {
      ...table,
      hasNote: isCut,
      height: getTableHeight(table.cohortCount, isCut),
    };
  }

  const rowsHeight = height - PADDING * 2 - ROW_HEIGHT - GAP;
  const countFittingCohorts = (available: number) =>
    Math.min(
      Math.max(Math.floor((available + GAP) / (ROW_HEIGHT + GAP)), 1),
      cohortCount,
    );
  const whole = getLayout(countFittingCohorts(rowsHeight));
  // A box too short for a cohort and the note keeps the cohort.
  const hasNote = whole.isCut && rowsHeight - NOTE_HEIGHT >= ROW_HEIGHT;
  const { table } = hasNote
    ? getLayout(countFittingCohorts(rowsHeight - NOTE_HEIGHT))
    : whole;
  return { ...table, hasNote, height };
};

type Shown = { shown: number; total: number };

type NoteInput = {
  cohorts: Shown;
  periods: Shown;
  keepsLatestCohorts: boolean;
  periodUnit: DatetimeUnit | undefined;
};

const getCohortsNote = ({ shown, total }: Shown, keepsLatest: boolean) =>
  keepsLatest
    ? t`Showing the latest ${shown} of ${total} cohorts`
    : t`Showing the first ${shown} of ${total} cohorts`;

// A whole phrase per unit, since a translation can't be made of placeholders alone.
const getPeriodsNote = (
  { shown, total }: Shown,
  unit: DatetimeUnit | undefined,
) =>
  match(unit)
    .with("day", () => t`Showing the first ${shown} of ${total} days`)
    .with("week", () => t`Showing the first ${shown} of ${total} weeks`)
    .with("month", () => t`Showing the first ${shown} of ${total} months`)
    .otherwise(() => t`Showing the first ${shown} of ${total} periods`);

export const getCohortTableNote = ({
  cohorts,
  periods,
  keepsLatestCohorts,
  periodUnit,
}: NoteInput): string =>
  [
    cohorts.shown < cohorts.total
      ? getCohortsNote(cohorts, keepsLatestCohorts)
      : null,
    periods.shown < periods.total ? getPeriodsNote(periods, periodUnit) : null,
  ]
    .filter(isNotNull)
    .join(". ");
