import { createContext, useContext, useMemo } from "react";

import { useMetricsViewerContext } from "metabase/metrics-viewer/context";
import {
  type DimensionPickerSidebarCategory,
  getDimensionBreakoutConfig,
  getDimensionsByType,
} from "metabase/metrics-viewer/utils";

/** A dimension its author mapped: one column per metric slot, in slot order. */
export type OwnDimension = {
  id: string;
  name: string;
  columnIds: (string | undefined)[];
};

/**
 * DSN-785 prototype: the dimensions the author gave the metric on screen. Break
 * out lists these in place of the ones the viewer matches by itself.
 */
export const OwnDimensionsContext = createContext<OwnDimension[] | undefined>(
  undefined,
);

/** The author's dimensions as Break out's rows, once each slot has a column. */
export function useOwnDimensionCategories():
  | DimensionPickerSidebarCategory[]
  | undefined {
  const ownDimensions = useContext(OwnDimensionsContext);
  const { definitions, metricSlots } = useMetricsViewerContext();

  return useMemo(
    () =>
      ownDimensions?.flatMap(({ id, name, columnIds }) => {
        const columns = metricSlots.flatMap(({ slotIndex, sourceId }) => {
          const definition = definitions[sourceId]?.definition;
          const columnId = columnIds[slotIndex];
          const column =
            definition && columnId
              ? getDimensionsByType(definition).get(columnId)
              : undefined;
          return column ? [{ slotIndex, column }] : [];
        });
        const [first] = columns;
        if (!first || columns.length < metricSlots.length) {
          return [];
        }
        const type = first.column.dimensionType;
        const config = getDimensionBreakoutConfig(type);
        return [
          {
            key: `own:${id}`,
            name,
            icon: first.column.icon,
            // The columns are chosen in the Dimensions tab, not here.
            targetItems: [],
            dimensionBreakoutInfo: {
              // Another mapping is another breakout, so a changed one isn't stale.
              id:
                config.matchMode === "aggregate"
                  ? config.fixedId
                  : `own:${columns.map(({ column }) => column.id).join()}`,
              type,
              label: name,
              dimensionMapping: Object.fromEntries(
                columns.map(({ slotIndex, column }) => [slotIndex, column.id]),
              ),
            },
          },
        ];
      }),
    [ownDimensions, definitions, metricSlots],
  );
}
