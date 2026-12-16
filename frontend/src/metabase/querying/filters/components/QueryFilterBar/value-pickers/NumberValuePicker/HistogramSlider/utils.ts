import type { Histogram } from "../histogram";

export type Bin = { start: number; end: number; isLast: boolean };

export const getBins = ({ min, max, counts }: Histogram): Bin[] => {
  const binWidth = (max - min) / counts.length;
  return counts.map((_, index) => ({
    start: min + binWidth * index,
    end: min + binWidth * (index + 1),
    isLast: index === counts.length - 1,
  }));
};

export const clamp = (value: number, min: number, max: number) =>
  Math.min(Math.max(value, min), max);

export const getNearestIndex = (values: readonly number[], target: number) =>
  values.reduce((nearest, value, index) => {
    const distance = Math.abs(value - target);
    const nearestDistance = Math.abs(values[nearest] - target);
    const isCloser = distance < nearestDistance;
    const isSameAndAhead = distance === nearestDistance && target > value;
    return isCloser || isSameAndAhead ? index : nearest;
  }, 0);

export const moveThumb = (
  values: readonly number[],
  index: number,
  value: number,
) => {
  const lower = values[index - 1] ?? -Infinity;
  const upper = values[index + 1] ?? Infinity;
  return values.map((current, currentIndex) =>
    currentIndex === index ? clamp(value, lower, upper) : current,
  );
};
