import type { CardId } from "metabase-types/api";

import { SessionStore, useSessionState } from "../sessionStore";

import {
  type MetricDimension,
  type NewMetricMapping,
  isEmptyDimension,
  mappingProblem,
} from "./data";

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

/** Each metric's default dimension by id, "" for none. */
const DEFAULT_DIMENSIONS = new SessionStore<string>();

/** A metric's default dimension: its time dimension until someone picks another. */
export function useDefaultDimension(
  cardId: string,
  dimensions: MetricDimension[],
): [string, (dimensionId: string) => void] {
  const timeDimension = dimensions.find(
    (dimension) => dimension.kind === "date" && !isEmptyDimension(dimension),
  );
  return useSessionState(DEFAULT_DIMENSIONS, cardId, timeDimension?.id ?? "");
}
