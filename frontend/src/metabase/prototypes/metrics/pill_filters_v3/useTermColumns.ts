import { useEffect, useMemo } from "react";
import { shallowEqual } from "react-redux";

import { measureApi } from "metabase/api/measure";
import { metricApi } from "metabase/api/metric";
import { useDispatch, useSelector } from "metabase/redux";

import { toMappingDimensions } from "../dimension_side_by_side/apiDimensions";
import type { TermSource } from "../dimension_side_by_side/data";
import type { MetricDraft } from "../explorer_v3/formula";

const { getMeasure } = measureApi.endpoints;
const { getMetric } = metricApi.endpoints;

const parseTerm = (termId: string) => {
  const [type, rawId] = termId.split(":");
  return { isMeasure: type === "measure", id: Number(rawId) };
};

/** The formula's measures and one-table metrics, with the ones inside its other metrics. */
export const sourceTermsOf = (
  { formula }: MetricDraft,
  inner: TermSource["inner"],
): string[] => {
  const ids = formula.flatMap((token) => {
    if (token.kind !== "term") {
      return [];
    }
    const definition = inner(token.measureId);
    return definition ? sourceTermsOf(definition, inner) : [token.measureId];
  });
  return [...new Set(ids)];
};

/**
 * Each term's columns, requested one term at a time like the chart does: the
 * list of measures can come without them.
 */
export function useTermColumns(termIds: string[]) {
  const dispatch = useDispatch();
  const key = termIds.join();
  const terms = useMemo(
    () =>
      (key ? key.split(",") : []).map((termId) => {
        const { isMeasure, id } = parseTerm(termId);
        return {
          termId,
          request: (forceRefetch: boolean) =>
            isMeasure
              ? dispatch(getMeasure.initiate(id, { forceRefetch }))
              : dispatch(getMetric.initiate(id, { forceRefetch })),
          select: isMeasure ? getMeasure.select(id) : getMetric.select(id),
        };
      }),
    [key, dispatch],
  );

  useEffect(() => {
    const requests = terms.map(({ request }) => request(false));
    return () => requests.forEach((request) => request.unsubscribe());
  }, [terms]);

  const results = useSelector(
    (state) => terms.map(({ select }) => select(state)),
    shallowEqual,
  );
  const failedIndexes = results.flatMap(({ data, isError }, index) =>
    isError && !data ? [index] : [],
  );

  return {
    dimensionsOf: (termId: string) => {
      const index = terms.findIndex((term) => term.termId === termId);
      return toMappingDimensions(results[index]?.data?.dimensions ?? undefined);
    },
    isLoading: results.some(({ data, isError }) => !data && !isError),
    failedIds: failedIndexes.map((index) => terms[index].termId),
    retry: () =>
      failedIndexes.forEach((index) => {
        // The effect above holds the subscription.
        terms[index].request(true).unsubscribe();
      }),
  };
}
