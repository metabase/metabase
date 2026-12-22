import { match } from "ts-pattern";
import { t } from "ttag";

import type { DatetimeUnit } from "metabase-types/api";

export const FONT_SIZE = 12;
export const ROW_HEIGHT = 30;
export const GAP = 1;
export const PADDING = 4;
export const CELL_PADDING = 8;
export const PERIOD_CELL_PADDING = 6;
export const MIN_PERIOD_WIDTH = 44;
export const MAX_LABEL_WIDTH = 160;
export const NOTE_HEIGHT = 28;

// About as tall as the tallest small multiples image, which is the tallest
// image the backend already renders.
export const MAX_COHORTS = 150;

type LayoutInput = {
  cohortCount: number;
  // By the count of shown cohorts, since fewer cohorts can have fewer periods.
  getPeriodWidths: (shownCohortCount: number) => readonly number[];
  // Includes the gap after each lead column.
  leadWidth: number;
  width: number;
  height: number | undefined;
  fitWithinBounds: boolean;
};

export type CohortTableLayout = {
  cohortCount: number;
  periodCount: number;
  periodWidth: number;
  hasNote: boolean;
  height: number;
};

const getTableHeight = (cohortCount: number, hasNote: boolean) =>
  PADDING * 2 +
  ROW_HEIGHT +
  cohortCount * (GAP + ROW_HEIGHT) +
  (hasNote ? NOTE_HEIGHT : 0);

// Every shown period gets one width. A period that isn't shown doesn't widen
// the ones that are.
const fitPeriods = (widths: readonly number[], available: number) => {
  // No more periods can fit than the narrowest ones would.
  const candidates = widths.slice(
    0,
    Math.max(Math.ceil(available / (MIN_PERIOD_WIDTH + GAP)), 1),
  );
  const widestSoFar = candidates.map((_, index) =>
    Math.max(...candidates.slice(0, index + 1)),
  );
  const count = Math.max(
    widestSoFar.filter(
      (width, index) => (index + 1) * (width + GAP) - GAP <= available,
    ).length,
    Math.min(widths.length, 1),
  );
  return {
    count,
    width: widestSoFar[count - 1] ?? MIN_PERIOD_WIDTH,
    isCut: count < widths.length,
  };
};

// Without `fitWithinBounds` the image grows with its cohorts, up to
// `MAX_COHORTS`. With it, `height` is the whole image, and only the cohorts
// that fit are drawn.
export const getCohortTableLayout = ({
  cohortCount,
  getPeriodWidths,
  leadWidth,
  width,
  height,
  fitWithinBounds,
}: LayoutInput): CohortTableLayout => {
  const getLayout = (shownCohortCount: number, hasRoomForNote: boolean) => {
    const periods = fitPeriods(
      getPeriodWidths(shownCohortCount),
      width - PADDING * 2 - leadWidth,
    );
    return {
      cohortCount: shownCohortCount,
      periodCount: periods.count,
      periodWidth: periods.width,
      hasNote:
        hasRoomForNote || shownCohortCount < cohortCount || periods.isCut,
    };
  };

  if (!fitWithinBounds || height === undefined) {
    const layout = getLayout(Math.min(cohortCount, MAX_COHORTS), false);
    return {
      ...layout,
      height: getTableHeight(layout.cohortCount, layout.hasNote),
    };
  }

  const rowsHeight = height - PADDING * 2 - ROW_HEIGHT - GAP;
  const countFittingCohorts = (available: number) =>
    Math.min(
      Math.max(Math.floor((available + GAP) / (ROW_HEIGHT + GAP)), 1),
      cohortCount,
    );
  const layoutWithoutNote = getLayout(countFittingCohorts(rowsHeight), false);
  const layout = layoutWithoutNote.hasNote
    ? getLayout(countFittingCohorts(rowsHeight - NOTE_HEIGHT), true)
    : layoutWithoutNote;
  return { ...layout, height };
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
    ? t`Showing the latest ${shown} of ${total} cohorts.`
    : t`Showing the first ${shown} of ${total} cohorts.`;

// A whole phrase per unit, since a translation can't be made of placeholders alone.
const getPeriodsNote = (
  { shown, total }: Shown,
  unit: DatetimeUnit | undefined,
) =>
  match(unit)
    .with("day", () => t`Showing the first ${shown} of ${total} days.`)
    .with("week", () => t`Showing the first ${shown} of ${total} weeks.`)
    .with("month", () => t`Showing the first ${shown} of ${total} months.`)
    .otherwise(() => t`Showing the first ${shown} of ${total} periods.`);

export const getCohortTableNote = ({
  cohorts,
  periods,
  keepsLatestCohorts,
  periodUnit,
}: NoteInput): string | null => {
  const notes = [
    cohorts.shown < cohorts.total
      ? getCohortsNote(cohorts, keepsLatestCohorts)
      : null,
    periods.shown < periods.total ? getPeriodsNote(periods, periodUnit) : null,
  ].filter((note): note is string => note !== null);
  return notes.length > 0 ? notes.join(" ") : null;
};
