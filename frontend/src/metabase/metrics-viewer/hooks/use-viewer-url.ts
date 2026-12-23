import { createContext, useContext, useEffect, useRef } from "react";
import { t } from "ttag";

import { useToast } from "metabase/common/hooks";
import type { Location } from "metabase/router";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import type { MeasureId } from "metabase-types/api";
import type { MetricId } from "metabase-types/api/metric";

import {
  type MetricsViewerDimensionBreakoutState,
  type MetricsViewerFormulaEntity,
  type MetricsViewerPageState,
  isExpressionEntry,
  isMetricEntry,
} from "../types/viewer-state";
import { parseSourceId } from "../utils/source-ids";
import {
  type SerializedMetricsViewerPageState,
  decodeState,
  deserializeDimensionBreakout,
  deserializeFormulaEntities,
  encodeState,
  stateToSerializedState,
} from "../utils/url-serialization";

export interface LoadSourcesRequest {
  metricIds: MetricId[];
  measureIds: MeasureId[];
}

/**
 * DSN-785 prototype: a viewer inside a side panel, next to the page's own one,
 * keeps its state to itself instead of syncing it with the URL.
 */
export const DetachedViewerContext = createContext(false);

export function useViewerUrl(
  state: MetricsViewerPageState,
  initialize: (state: MetricsViewerPageState) => void,
  onLoadSources: (request: LoadSourcesRequest) => void,
  location: Location,
  setFormulaEntities: (
    entities: MetricsViewerFormulaEntity[],
    slotMapping?: Map<number, number>,
  ) => void,
  setInitialLoadComplete: (initialLoadComplete: boolean) => void,
): void {
  const navigate = useNavigate();
  const [sendToast] = useToast();
  const lastHashRef = useRef<string | null>(null);
  const isDetached = useContext(DetachedViewerContext);

  // sync URL to state
  useEffect(() => {
    if (isDetached) {
      setInitialLoadComplete(true);
      return;
    }
    try {
      let hash = location.hash.slice(1);
      let serializedState: SerializedMetricsViewerPageState;

      if (!hash) {
        const params = new URLSearchParams(location.search);
        const metricId = params.get("metricId");
        const measureId = params.get("measureId");
        if (metricId || measureId) {
          const entity = metricId
            ? { type: "metric" as const, id: parseInt(metricId, 10) }
            : { type: "measure" as const, id: parseInt(measureId!, 10) };
          serializedState = {
            formulaEntities: [entity],
            dimensionBreakouts: [],
            selectedDimensionBreakoutId: null,
            showColumnLabels: false,
          };
          const encodedHash = encodeState(serializedState);
          if (encodedHash === undefined) {
            setInitialLoadComplete(true);
            return;
          }
          hash = encodedHash;
        } else {
          serializedState = decodeState(hash);
        }
      } else {
        serializedState = decodeState(hash);
      }

      if (hash === lastHashRef.current) {
        setInitialLoadComplete(true);
        return;
      }
      lastHashRef.current = hash;

      if (serializedState.dimensionBreakouts.length > 0) {
        const dimensionBreakouts: MetricsViewerDimensionBreakoutState[] =
          serializedState.dimensionBreakouts.map(deserializeDimensionBreakout);

        initialize({
          definitions: {},
          formulaEntities: [],
          dimensionBreakouts,
          selectedDimensionBreakoutId:
            serializedState.selectedDimensionBreakoutId,
          showColumnLabels: serializedState.showColumnLabels ?? false,
        });
      }

      const metricIds: MetricId[] = [];
      const measureIds: MeasureId[] = [];

      const restoredFormulaEntities =
        deserializeFormulaEntities(serializedState);

      restoredFormulaEntities.forEach((entity) => {
        if (isMetricEntry(entity)) {
          const { type, id } = parseSourceId(entity.id);
          if (type === "metric") {
            metricIds.push(id);
          } else if (type === "measure") {
            measureIds.push(id);
          }
        }
        if (isExpressionEntry(entity)) {
          entity.tokens.forEach((token) => {
            if (token.type === "metric") {
              const { type, id } = parseSourceId(token.sourceId);
              if (type === "metric") {
                metricIds.push(id);
              } else if (type === "measure") {
                measureIds.push(id);
              }
            }
          });
        }
      });

      if (metricIds.length > 0 || measureIds.length > 0) {
        onLoadSources({
          metricIds,
          measureIds,
        });
      } else {
        setInitialLoadComplete(true);
      }

      if (restoredFormulaEntities.length > 0) {
        setFormulaEntities(restoredFormulaEntities);
      }
    } catch (error) {
      console.error(error);
      setInitialLoadComplete(true);
      sendToast({
        variant: "negative",
        message: t`There was a problem restoring the page state`,
      });
    }
  }, [
    isDetached,
    location,
    initialize,
    onLoadSources,
    setFormulaEntities,
    setInitialLoadComplete,
    sendToast,
  ]);

  // sync state to URL
  useEffect(() => {
    if (isDetached) {
      return;
    }
    // don't update URL until state is fully resolved
    // definitions are loaded and there are no outstanding SerializedDefinitionInfos
    const definitionValues = Object.values(state.definitions);
    const hasPendingSerializedInfo = state.formulaEntities.some((entity) => {
      if (isMetricEntry(entity) && entity.serializedDefinitionInfo) {
        return true;
      }
      if (isExpressionEntry(entity)) {
        return entity.tokens.some(
          (token) => token.type === "metric" && token.serializedDefinitionInfo,
        );
      }
      return false;
    });
    if (
      definitionValues.length === 0 ||
      definitionValues.some((entry) => entry.definition === null) ||
      hasPendingSerializedInfo
    ) {
      return;
    }

    const serializedState = stateToSerializedState(state);
    const hash = encodeState(serializedState);
    if (hash !== undefined && hash !== lastHashRef.current) {
      lastHashRef.current = hash;
      // DSN-785 prototype (branch never merges): embedded under /prototypes
      // or in a metric's Definition or V7 Overview (Data Studio or main app), keep the state on the
      // current page instead of jumping to /explore.
      const isPrototype =
        window.location.pathname.startsWith("/prototypes") ||
        /^(\/data-studio\/library\/metrics\/(new|[^/]+\/query)|\/metric\/[^/]+(\/query)?\/?$)/.test(
          window.location.pathname,
        );
      const url = isPrototype
        ? `${window.location.pathname}${window.location.search}#${hash}`
        : Urls.metricsViewer(hash);
      // On the New metric page, Cancel goes back one entry, which has to leave the page.
      const isNewMetric =
        window.location.pathname === "/data-studio/library/metrics/new";
      if (!window.location.hash || isNewMetric) {
        navigate(url, { replace: true });
      } else {
        navigate(url);
      }
    }
  }, [isDetached, state, navigate]);
}
