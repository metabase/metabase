import type { ListItemWidths } from "./use-list-item-widths";

/**
 * Indexes of the items that fit on one collapsed row, in order. Priority items
 * get the space first, skipping any that don't fit; the first always fits.
 */
export function getCollapsedRowItemIndexes({
  itemWidths,
  availableWidth,
  gap,
  isPriority,
}: ListItemWidths & {
  isPriority: boolean[];
}): number[] {
  const indexes = itemWidths.map((_width, index) => index);
  const indexesByPriority = [
    ...indexes.filter((index) => isPriority[index]),
    ...indexes.filter((index) => !isPriority[index]),
  ];

  const { rowIndexes } = indexesByPriority.reduce(
    ({ rowIndexes, rowWidth }, index) => {
      const isFirst = rowIndexes.length === 0;
      const widthWithItem = isFirst
        ? itemWidths[index]
        : rowWidth + gap + itemWidths[index];

      return isFirst || widthWithItem <= availableWidth
        ? { rowIndexes: [...rowIndexes, index], rowWidth: widthWithItem }
        : { rowIndexes, rowWidth };
    },
    { rowIndexes: new Array<number>(), rowWidth: 0 },
  );

  return rowIndexes.sort((a, b) => a - b);
}
