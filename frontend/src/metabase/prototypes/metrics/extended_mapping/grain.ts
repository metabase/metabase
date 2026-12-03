import type { ColumnSpec } from "../explorer_v3/catalog";

import { GRAINS, PARENTS } from "./catalog";
import type { Component, Match } from "./matching";

/** The tables a term reads: several for a metric over more than one. */
export const tablesOf = ({ dimensions }: Component) => [
  ...new Set(
    dimensions.flatMap(({ columns }) => columns.map((column) => column.table)),
  ),
];

/** The table a column lives in, wherever it's read from. */
const homeOf = (column: ColumnSpec) => column.field.split(".")[0];

/** What one row of the term stands for: "invoice". None for a term over several tables. */
export const grainOf = (component: Component) => {
  const [table, ...others] = tablesOf(component);
  return table && others.length === 0 ? GRAINS[table] : undefined;
};

const capitalize = (text: string) =>
  text.charAt(0).toUpperCase() + text.slice(1);

const isParent = (child: string | undefined, parent: string | undefined) =>
  child != null && parent != null && PARENTS[child]?.table === parent;

/**
 * Every column behind a match, with the term it belongs to. A term that is
 * itself a metric brings one per table, so a risky match made inside it shows
 * on the metrics built on it.
 */
const columnsOf = (match: Match) =>
  Object.entries(match.members).flatMap(([termId, member]) =>
    member.columns.map((column) => ({ termId, column })),
  );

/** Something the author should know before trusting a match, in a few short parts. */
export type MatchWarning = {
  /**
   * A warning is a fact about the data. A hint only follows from how the
   * tables relate: whether it matters depends on what the measures mean.
   */
  level: "warning" | "hint";
  title: string;
  /** What is matched: each column and what sets it apart. */
  sides: { name: string; detail: string }[];
  /** What goes wrong, in a sentence. */
  note: string;
  /** The metric it was matched in, when it wasn't matched here. */
  source?: string;
};

/** Its columns are on tables where one row of one has many of the other. */
function grainWarning(
  match: Match,
  components: Component[],
): MatchWarning | undefined {
  const entries = columnsOf(match);
  for (const { termId, column: finer } of entries) {
    for (const { termId: otherId, column: coarser } of entries) {
      const finerLevel = GRAINS[homeOf(finer) ?? ""];
      const coarserLevel = GRAINS[homeOf(coarser) ?? ""];
      if (
        !isParent(homeOf(finer), homeOf(coarser)) ||
        !finerLevel ||
        !coarserLevel
      ) {
        continue;
      }
      return {
        level: "hint",
        title:
          match.kind === "date"
            ? "These dates have different sources"
            : "These have different sources",
        sides: [
          { name: finer.column, detail: capitalize(finerLevel) },
          { name: coarser.column, detail: capitalize(coarserLevel) },
        ],
        note: `One ${coarserLevel} has many ${finerLevel}s. Check that the chart reads as you expect.`,
        // Matched inside a term that is a metric: say where it comes from.
        source:
          termId === otherId
            ? components.find(({ id }) => id === termId)?.name
            : undefined,
      };
    }
  }
  return undefined;
}

/** The two sides' known values don't line up. */
function overlapWarning(match: Match): MatchWarning | undefined {
  const columns = columnsOf(match).map(({ column }) => column);
  for (const [index, a] of columns.entries()) {
    for (const b of columns.slice(index + 1)) {
      if (!a.values || !b.values || a.field === b.field) {
        continue;
      }
      const all = new Set([...a.values, ...b.values]);
      const common = a.values.filter((value) => b.values?.includes(value));
      if (common.length === all.size) {
        continue;
      }
      return {
        level: "warning",
        title:
          common.length === 0
            ? "No values in common"
            : `Only ${common.length} of ${all.size} values in common`,
        sides: [
          { name: a.column, detail: a.values.join(", ") },
          { name: b.column, detail: b.values.join(", ") },
        ],
        note:
          common.length === 0
            ? "Every group will have only one side of the metric."
            : "The other values will have only one side of the metric.",
      };
    }
  }
  return undefined;
}

/** Everything the author should know before trusting a match. */
export const matchWarnings = (
  match: Match,
  components: Component[],
): MatchWarning[] =>
  [overlapWarning(match), grainWarning(match, components)].filter(
    (warning) => warning != null,
  );
