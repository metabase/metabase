import type { CardId } from "metabase-types/api";

import { SessionStore, useSessionState } from "../sessionStore";

import { type NewMetricMapping, mappingProblem } from "./data";

const SAVED_MAPPINGS = new SessionStore<NewMetricMapping | undefined>();

export const saveMapping = (cardId: CardId, mapping: NewMetricMapping) =>
  SAVED_MAPPINGS.set(String(cardId), mapping);

/**
 * The dimensions a metric was created with in this session, `undefined` for
 * any other metric. Changes are kept only once every dimension is mapped.
 */
export function useSavedMapping(cardId: string) {
  const [mapping, setMapping] = useSessionState(
    SAVED_MAPPINGS,
    cardId,
    undefined,
  );
  return (
    mapping && {
      terms: mapping.terms,
      dimensions: mapping.dimensions,
      onChange: (dimensions: NewMetricMapping["dimensions"]) => {
        const changed = { ...mapping, dimensions };
        if (mappingProblem(changed) === undefined) {
          setMapping(changed);
        }
      },
    }
  );
}
