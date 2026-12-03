import type { DefinitionVariant } from "metabase/common/metrics/definition-prototype";

import { EXAMPLES as V3_EXAMPLES } from "../explorer_v3/examples";
import { EXAMPLES as EXTENDED_MAPPING_EXAMPLES } from "../extended_mapping/catalog";
import { SessionStore, useSessionState } from "../sessionStore";

type ExampleOption = { id: string; name: string; hint: string };

/** The examples each definition prototype can load into a metric. */
export const EXAMPLES_BY_VARIANT: Record<DefinitionVariant, ExampleOption[]> = {
  "extended-mapping": EXTENDED_MAPPING_EXAMPLES,
  "filters-in-pill": V3_EXAMPLES,
  current: [],
};

/** The example picked for a metric in a prototype; "" means the metric itself. */
const CHOICES = new SessionStore<string>();

export function useChosenExample(
  variant: DefinitionVariant,
  cardId: string,
): [string | undefined, (exampleId: string | undefined) => void] {
  const [choice, setChoice] = useSessionState(
    CHOICES,
    `${variant}:${cardId}`,
    "",
  );
  return [choice || undefined, (exampleId) => setChoice(exampleId ?? "")];
}
