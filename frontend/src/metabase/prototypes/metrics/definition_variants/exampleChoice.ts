import { skipToken, useGetCardQuery } from "metabase/api";
import type {
  DefinitionVariant,
  DimensionVariant,
  NewMetricVariant,
} from "metabase/common/metrics/definition-prototype";
import type { CardId } from "metabase-types/api";

import {
  SIDE_BY_SIDE_EXAMPLES,
  V5_SIDE_BY_SIDE_EXAMPLES,
} from "../dimension_side_by_side/data";
import { PICKER_EXAMPLES as V3_EXAMPLES } from "../explorer_v3/examples";
import { EXAMPLES as EXTENDED_MAPPING_EXAMPLES } from "../extended_mapping/catalog";
import { SessionStore, useSessionState } from "../sessionStore";

type ExampleOption = { id: string; name: string; hint: string };

/** The examples each definition prototype can load into a metric. */
export type PrototypeVariant =
  | DefinitionVariant
  | NewMetricVariant
  | Exclude<DimensionVariant, "none">
  /** V5 in the Dimensions tab: its own side-by-side mapping and examples. */
  | "v6"
  | "v5-dimensions";

const EXAMPLES_BY_VARIANT: Record<PrototypeVariant, ExampleOption[]> = {
  "extended-mapping": EXTENDED_MAPPING_EXAMPLES,
  "filters-in-pill": V3_EXAMPLES,
  v5: V3_EXAMPLES,
  v6: V3_EXAMPLES,
  v7: V3_EXAMPLES,
  v8: V3_EXAMPLES,
  v9: V3_EXAMPLES,
  "v8-notebook-picker": V3_EXAMPLES,
  "v8-beside-chart": V3_EXAMPLES,
  "v7-one-page": V3_EXAMPLES,
  "v7-tabs": V3_EXAMPLES,
  "v7-step-title": V3_EXAMPLES,
  "v7-bottom-bar": V3_EXAMPLES,
  "popover-c": V3_EXAMPLES,
  "bar-below": V3_EXAMPLES,
  "v7-custom-expression": V3_EXAMPLES,
  "v7-custom-expression-2": V3_EXAMPLES,
  "v7-tab-rework": V3_EXAMPLES,
  "v5-dimensions": V5_SIDE_BY_SIDE_EXAMPLES,
  current: [],
  "v3-side-by-side": SIDE_BY_SIDE_EXAMPLES,
  "v4-side-by-side": SIDE_BY_SIDE_EXAMPLES,
  "v4-alien-spaceship": SIDE_BY_SIDE_EXAMPLES,
};

/** Labelled New and listed first, in this order. */
const NEW_EXAMPLE_IDS = [
  "library-cancellations-per-new-account",
  "reviews-per-order",
  "net-revenue-per-google-customer",
];

/** A variant's examples as its picker lists them, the new ones apart. */
export function pickerExamples(variant: PrototypeVariant) {
  const examples = EXAMPLES_BY_VARIANT[variant];
  return {
    newExamples: NEW_EXAMPLE_IDS.flatMap(
      (newId) => examples.find(({ id }) => id === newId) ?? [],
    ),
    otherExamples: examples.filter(({ id }) => !NEW_EXAMPLE_IDS.includes(id)),
  };
}

/** The example picked for a metric in a prototype; "" means the metric itself. */
const CHOICES = new SessionStore<string>();

/** Opens a metric as itself, even when it's named after an example. */
export const chooseNoExample = (
  variant: PrototypeVariant,
  cardId: CardId | string,
) => CHOICES.set(`${variant}:${cardId}`, "");

/** Where a saved metric's definition is kept for the session. */
export const definitionSessionKey = (
  variant: DefinitionVariant,
  cardId: CardId,
  exampleId = "",
) => `${variant}:${cardId}:${exampleId}`;

export function useChosenExample(
  variant: PrototypeVariant,
  cardId: string,
): [string | undefined, (exampleId: string | undefined) => void] {
  // The New metric page's scope ("new") is not a card.
  const id = Number(cardId);
  const { data: card } = useGetCardQuery(
    Number.isInteger(id) && id > 0 ? { id } : skipToken,
  );
  // A metric named after an example, like the seeded ones, starts as it.
  const namesake = EXAMPLES_BY_VARIANT[variant].find(
    ({ name }) => name === card?.name,
  );
  const [choice, setChoice] = useSessionState(
    CHOICES,
    `${variant}:${cardId}`,
    namesake?.id ?? "",
  );
  return [choice || undefined, (exampleId) => setChoice(exampleId ?? "")];
}
