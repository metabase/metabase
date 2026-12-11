import type { RowValue, RowValues } from "metabase-types/api";

/**
 * The indexes of up to `count` rows that show different results, in query order. The
 * results are the values from `resultStart` on. The same rows always give the same
 * indexes, because the choice depends only on the values and their order.
 *
 * With `count` different results or fewer, every result shows, and each one repeats in
 * turn. With more, a single numeric result spreads from its smallest to its largest
 * value, with one empty result when there is one. Other results are taken at even steps
 * through the order in which they first appear.
 */
export function sampleRowIndexes(
  rows: RowValues[],
  resultStart: number,
  count: number,
): number[] {
  const indexes = rows.map((_, index) => index);
  if (rows.length <= count) {
    return indexes;
  }

  const groups = groupIndexesByResult(rows, resultStart);
  const picked = pickFromGroups(rows, resultStart, groups, count);
  return picked.sort((a, b) => a - b);
}

function pickFromGroups(
  rows: RowValues[],
  resultStart: number,
  groups: number[][],
  count: number,
) {
  if (groups.length <= count) {
    return pickInTurn(groups, count);
  }
  if (hasSingleNumericResult(rows, resultStart)) {
    return pickNumericSpread(rows, resultStart, count);
  }
  return pickAtEvenSteps(groups, count).map(([firstIndex]) => firstIndex);
}

/** Row indexes that have the same results, in the order in which they first appear. */
function groupIndexesByResult(rows: RowValues[], resultStart: number) {
  const groups = new Map<string, number[]>();
  rows.forEach((row, index) => {
    const key = JSON.stringify(row.slice(resultStart));
    const group = groups.get(key);
    if (group) {
      group.push(index);
    } else {
      groups.set(key, [index]);
    }
  });
  return [...groups.values()];
}

function pickInTurn(groups: number[][], count: number) {
  const picked: number[] = [];
  const maxGroupSize = Math.max(...groups.map((group) => group.length));
  for (let turn = 0; turn < maxGroupSize && picked.length < count; turn++) {
    groups.forEach((group) => {
      if (turn < group.length && picked.length < count) {
        picked.push(group[turn]);
      }
    });
  }
  return picked;
}

function pickAtEvenSteps<T>(items: T[], count: number): T[] {
  if (items.length <= count) {
    return items;
  }
  const step = (items.length - 1) / Math.max(count - 1, 1);
  return Array.from({ length: count }, (_, i) => items[Math.round(i * step)]);
}

function pickNumericSpread(
  rows: RowValues[],
  resultIndex: number,
  count: number,
) {
  const emptyIndexes: number[] = [];
  const valueIndexes: number[] = [];
  rows.forEach((row, index) => {
    (row[resultIndex] === null ? emptyIndexes : valueIndexes).push(index);
  });
  const sortedIndexes = valueIndexes.sort(
    (a, b) =>
      Number(rows[a][resultIndex]) - Number(rows[b][resultIndex]) || a - b,
  );
  const spreadCount = emptyIndexes.length > 0 ? count - 1 : count;
  return [
    ...pickAtEvenSteps(sortedIndexes, spreadCount),
    ...emptyIndexes.slice(0, 1),
  ];
}

function hasSingleNumericResult(rows: RowValues[], resultStart: number) {
  return rows.every(
    (row) =>
      row.length - resultStart === 1 && isNumberOrEmpty(row[resultStart]),
  );
}

function isNumberOrEmpty(value: RowValue) {
  return value === null || typeof value === "number";
}
