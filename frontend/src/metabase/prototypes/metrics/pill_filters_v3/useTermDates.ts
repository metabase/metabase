/* eslint-disable boundaries/element-types -- throwaway prototype: drives the real Metrics Viewer. */
import { useEffect } from "react";

import { getDimensionDescriptors } from "metabase/common/metrics/utils/dimension-descriptors";
import type { UseViewerStateResult } from "metabase/metrics-viewer/types";
import type { MetricDefinition } from "metabase-lib/metric";

import type { FormulaToken } from "../explorer_v3/formula";

const ownDateId = (definition: MetricDefinition, date: string) =>
  [...getDimensionDescriptors(definition).values()].find(
    ({ displayName, dimensionType, group }) =>
      displayName === date &&
      dimensionType === "time" &&
      group?.type !== "connection",
  )?.id;

/**
 * Charts each term by its own date when its metric picked one, so one measure
 * can count by Canceled At on top and Created At below. The viewer would read
 * the same column for both. A date the author picks in the chart stays.
 */
export function useTermDates(
  viewerState: UseViewerStateResult,
  formula: FormulaToken[],
) {
  const {
    definitions,
    formulaEntities,
    metricSlots,
    activeDimensionBreakout,
    updateActiveDimensionBreakout,
  } = viewerState;
  const isTime = activeDimensionBreakout?.type === "time";

  useEffect(() => {
    if (!isTime) {
      return;
    }
    const terms = formula.filter((token) => token.kind === "term");
    const dates = Object.fromEntries(
      metricSlots.flatMap(({ slotIndex, sourceId }) => {
        const date = terms[slotIndex]?.date;
        const definition = definitions[sourceId]?.definition;
        const id = date && definition ? ownDateId(definition, date) : undefined;
        return id ? [[slotIndex, id]] : [];
      }),
    );
    if (Object.keys(dates).length > 0) {
      updateActiveDimensionBreakout((breakout) => ({
        ...breakout,
        dimensionMapping: { ...breakout.dimensionMapping, ...dates },
      }));
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps -- only when the viewer gets a new formula or goes back to time
  }, [formulaEntities, definitions, isTime]);
}
