import type { Dimension } from "../explorer_v3/dimensions";
import { COMPOSITE_PREFIX } from "../explorer_v3/examples";

import { EXAMPLES, SAVED_METRICS } from "./catalog";

// As in MetricCreationPrototype's URLs.
const EXAMPLE = "example-";

const savedIdOf = (termId: string) =>
  termId.startsWith(COMPOSITE_PREFIX)
    ? termId.slice(COMPOSITE_PREFIX.length)
    : undefined;

/** A saved metric's dimensions under the names its author gave them. */
export const withAuthorNames = <
  T extends { id: string; dimensions: Dimension[] },
>(
  term: T,
): T => {
  const named = SAVED_METRICS.find(
    ({ id }) => id === savedIdOf(term.id),
  )?.named;
  return named
    ? {
        ...term,
        dimensions: term.dimensions.map((dimension) => {
          const label = named[dimension.id];
          // Its author settled it: to a metric built on this one it's a
          // dimension like any other, matched by its name.
          return label ? { ...dimension, label, tier: "field" } : dimension;
        }),
      }
    : term;
};

/** Where to see how a saved metric used as a term is defined: the example with its formula. */
export const definitionHrefOf = (pathname: string, termId: string) => {
  const id = savedIdOf(termId);
  return EXAMPLES.some((example) => example.id === id)
    ? `${pathname}?metric=${EXAMPLE}${id}`
    : undefined;
};
