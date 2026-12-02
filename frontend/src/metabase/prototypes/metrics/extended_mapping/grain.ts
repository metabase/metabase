import type { Dimension } from "../explorer_v3/dimensions";

import { GRAINS, PARENTS } from "./catalog";
import type { Component, Match } from "./matching";

/** Two terms of which one's rows each belong to a row of the other's. */
export type GrainPair = {
  finer: Component;
  coarser: Component;
  /** What a row is: "invoice". */
  finerGrain: string;
  coarserGrain: string;
};

/** The one table a term reads, if it reads just one. */
const tableOf = ({ dimensions }: Component) => {
  const tables = new Set(
    dimensions.flatMap(({ columns }) => columns.map((column) => column.table)),
  );
  const [table] = tables;
  return tables.size === 1 ? table : undefined;
};

/** The table a dimension's column lives in, wherever it's read from. */
const homeOf = ({ columns }: Dimension) => columns[0]?.field.split(".")[0];

/** What one row of the term stands for: "invoice". */
export const grainOf = (component: Component) => {
  const table = tableOf(component);
  return table ? GRAINS[table] : undefined;
};

/** What the dimension describes: an invoice's own column, or its account's. */
export const levelOf = (dimension: Dimension) => {
  const home = homeOf(dimension);
  return home ? GRAINS[home] : undefined;
};

const isParent = (child: string | undefined, parent: string | undefined) =>
  child != null && parent != null && PARENTS[child]?.table === parent;

export const grainPairs = (components: Component[]): GrainPair[] =>
  components.flatMap((finer) =>
    components.flatMap((coarser): GrainPair[] => {
      const finerGrain = grainOf(finer);
      const coarserGrain = grainOf(coarser);
      return isParent(tableOf(finer), tableOf(coarser)) &&
        finerGrain &&
        coarserGrain
        ? [{ finer, coarser, finerGrain, coarserGrain }]
        : [];
    }),
  );

/** Why a match may mislead: its dimensions describe rows of different grains. */
export function grainWarning(match: Match): string | undefined {
  const members = Object.values(match.members);
  for (const finer of members) {
    for (const coarser of members) {
      const finerLevel = levelOf(finer);
      const coarserLevel = levelOf(coarser);
      if (
        isParent(homeOf(finer), homeOf(coarser)) &&
        finerLevel &&
        coarserLevel
      ) {
        if (match.kind === "date") {
          return `Each period will compare the ${finerLevel}s with ${finer.label} in it against only the ${coarserLevel}s with ${coarser.label} in it. One ${coarserLevel} keeps getting ${finerLevel}s after that period, so the two sides cover different ${coarserLevel}s.`;
        }
        return `${finer.label} is per ${finerLevel}, ${coarser.label} is per ${coarserLevel}. One ${coarserLevel} has many ${finerLevel}s, so the two sides may not line up.`;
      }
    }
  }
  return undefined;
}

/** Why a match may mislead: the two sides' known values don't line up. */
export function overlapWarning(match: Match): string | undefined {
  const [first, ...others] = Object.values(match.members);
  for (const other of others) {
    const [a] = first?.columns ?? [];
    const [b] = other.columns;
    if (!first || !a?.values || !b?.values || a.field === b.field) {
      continue;
    }
    const all = new Set([...a.values, ...b.values]);
    const common = a.values.filter((value) => b.values?.includes(value));
    if (common.length === 0) {
      return `No values in common: ${first.label} has ${a.values.join(", ")}; ${other.label} has ${b.values.join(", ")}. Split by this, each group has only one side of the metric.`;
    }
    if (common.length < all.size) {
      return `Only ${common.length} of ${all.size} values in common between ${first.label} and ${other.label}.`;
    }
  }
  return undefined;
}

/** Everything the author should know before trusting a match. */
export const matchWarning = (match: Match) =>
  [overlapWarning(match), grainWarning(match)].filter(Boolean).join(" ") ||
  undefined;
