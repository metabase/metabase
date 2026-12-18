import type { Dimension } from "../explorer_v3/dimensions";

import { GRAINS } from "./catalog";
import type { Component, Match } from "./matching";

const keyOf = ({ kind, columns: [column] }: Dimension) =>
  `${kind}/${column?.column}`;

/** Names some term has from two places, like the plan on the invoice and on its account. */
export const ambiguousNamesOf = (components: Component[]) =>
  new Set(
    components.flatMap(({ dimensions }) => {
      const keys = dimensions.map(keyOf);
      return keys.filter((key, index) => keys.indexOf(key) !== index);
    }),
  );

/** What to call a dimension, and whose it is when its name alone doesn't say. */
export function describeDimension(
  dimension: Dimension,
  ambiguous: Set<string>,
): { name: string; owner?: string } {
  const [column] = dimension.columns;
  if (!column || !ambiguous.has(keyOf(dimension))) {
    return { name: dimension.label.split(" → ").at(-1) ?? dimension.label };
  }
  const grain = GRAINS[column.field.split(".")[0] ?? ""];
  return {
    name: column.column,
    owner: grain
      ? grain.charAt(0).toUpperCase() + grain.slice(1)
      : (column.via ?? column.table),
  };
}

/** A dimension of the metric: what to call it and what to say next to the name. */
export function describeMatch(match: Match, ambiguous: Set<string>) {
  const sides = Object.values(match.members).map((member) =>
    describeDimension(member, ambiguous),
  );
  const names = [...new Set(sides.map(({ name }) => name))];
  const owner = [...new Set(sides.flatMap(({ owner }) => owner ?? []))].join(
    " · ",
  );
  const [first = match.name] = names;
  return {
    /** The author's name for it, or its first side's. */
    name: match.customName ?? first,
    /** The name it would have with none given. */
    defaultName: first,
    /** Whose it is, when its name alone doesn't say. */
    owner,
    /** Its sides are named differently and nobody chose between them. */
    needsName: names.length > 1 && match.customName == null,
  };
}
