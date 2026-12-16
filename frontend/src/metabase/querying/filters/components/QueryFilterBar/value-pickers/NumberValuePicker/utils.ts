import { match } from "ts-pattern";

import { parseNumber } from "metabase/utils/number";

import type { Bin } from "./HistogramSlider/utils";
import type { Histogram } from "./histogram";

export const toNumber = (value: unknown): number | null => {
  const number = typeof value === "number" ? value : parseNumber(String(value));
  return typeof number === "number" ? number : null;
};

export const getSliderValues = (
  operator: string,
  values: readonly (number | null)[],
  { min, max }: Histogram,
): number[] => {
  const [first, second] = values;
  return match(operator)
    .with("between", () => [first ?? min, second ?? max])
    .otherwise(() => [values.at(-1) ?? min]);
};

export const getChangedValues = (
  operator: string,
  values: readonly unknown[],
  sliderValues: readonly number[],
): unknown[] =>
  operator === "between"
    ? [...sliderValues]
    : [...values.slice(0, -1), ...sliderValues];

const hasValue = ({ start, end, isLast }: Bin, value: number) =>
  value >= start && (value < end || (isLast && value === end));

export const isBinSelected = (
  operator: string,
  values: readonly (number | null)[],
  bin: Bin,
) => {
  const numbers = values.flatMap((value) => (value === null ? [] : [value]));
  const [first, second] = values;
  if (operator !== "between" && numbers.length === 0) {
    return false;
  }
  return match(operator)
    .with(
      "between",
      () => bin.end > (first ?? -Infinity) && bin.start < (second ?? Infinity),
    )
    .with("=", () => numbers.some((value) => hasValue(bin, value)))
    .with("!=", () => !numbers.some((value) => hasValue(bin, value)))
    .with(">", ">=", () => bin.end > numbers[0])
    .with("<", "<=", () => bin.start < numbers[0])
    .otherwise(() => false);
};
