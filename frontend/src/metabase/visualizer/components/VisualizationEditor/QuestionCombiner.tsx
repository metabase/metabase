import { skipToken } from "@reduxjs/toolkit/query";
import { useEffect, useRef } from "react";
import { t } from "ttag";
import _ from "underscore";

import { useGetCardDimensionOptionsQuery } from "metabase/api";
import { useDispatch } from "metabase/redux";
import { useStore } from "metabase/redux/hooks";
import { getCurrentVisualizerState } from "metabase/visualizer/selectors";
import { addDataSource } from "metabase/visualizer/visualizer.slice";
import type { CardId, VisualizerVizDefinition } from "metabase-types/api";

import { useSeriesData } from "./SeriesManager";
import { getCardAxis } from "./card-axis";

/**
 * PROTOTYPE: adds the question with `cardId` to the chart in the visualizer,
 * with no UI. It does what "Add series" does: when the question has another
 * x-axis, it is regrouped onto the chart's x-axis. Then it gives the combined
 * visualization, or a message that says why the two can't be combined.
 */
export function QuestionCombiner({
  cardId,
  onCombined,
  onFailed,
}: {
  cardId: CardId;
  onCombined: (visualization: VisualizerVizDefinition) => void;
  onFailed: (message: string) => void;
}) {
  const dispatch = useDispatch();
  const store = useStore();
  const {
    isLoading,
    dataSources,
    orderedSources,
    dimensionOverrides,
    axis: seriesAxis,
    unsupportedSources,
  } = useSeriesData();
  const hasStarted = useRef(false);

  // The same request as in useSeriesData, to know when its answer is in
  const sourceCardIds = dataSources.map((source) => source.sourceId);
  const sourceOptions = useGetCardDimensionOptionsQuery(
    sourceCardIds.length > 0
      ? { card_ids: sourceCardIds, include_columns: true }
      : skipToken,
  );
  const isChartReady =
    dataSources.length > 0 &&
    !isLoading &&
    (sourceOptions.isSuccess || sourceOptions.isError);
  // The axis from the chart's data needs the data to be loaded. The axis from
  // the main question's grouping doesn't, and the drop target checks with it.
  const mainSource = orderedSources[0];
  const axis =
    seriesAxis ??
    (mainSource
      ? getCardAxis(
          sourceOptions.data?.[mainSource.sourceId],
          dimensionOverrides[mainSource.id],
        )
      : null);
  const isAlreadyInChart = dataSources.some(
    (source) => source.id === `card:${cardId}`,
  );

  const questionOptions = useGetCardDimensionOptionsQuery(
    isChartReady && axis && !isAlreadyInChart
      ? { card_ids: [cardId], axis }
      : skipToken,
  );

  useEffect(() => {
    if (hasStarted.current || !isChartReady) {
      return;
    }
    if (isAlreadyInChart) {
      hasStarted.current = true;
      onFailed(t`This question is already in the card.`);
      return;
    }
    if (!axis) {
      hasStarted.current = true;
      onFailed(
        unsupportedSources.length > 0
          ? t`This card can't take another question, because ${unsupportedSources
              .map((source) => source.name)
              .join(", ")} can't be regrouped.`
          : t`This card has no x-axis that another question can share.`,
      );
      return;
    }
    if (!questionOptions.isSuccess && !questionOptions.isError) {
      return;
    }
    hasStarted.current = true;

    const options = questionOptions.data?.[cardId];
    const match = options?.supported ? options.axis : undefined;
    if (!options || !match || match.status === "incompatible") {
      onFailed(
        options && !options.supported
          ? options.reason
          : match?.status === "incompatible"
            ? match.reason
            : t`This question can't use the x-axis of the card.`,
      );
      return;
    }

    dispatch(
      addDataSource({
        id: `card:${cardId}`,
        dimensionOverride:
          match.status === "regroup" ? match.override : undefined,
      }),
    )
      .unwrap()
      .then(() =>
        onCombined(
          _.pick(getCurrentVisualizerState(store.getState()), [
            "display",
            "columnValuesMapping",
            "settings",
            "dimensionOverrides",
          ]),
        ),
      )
      .catch(() => onFailed(t`The question couldn't be loaded.`));
  }, [
    axis,
    cardId,
    dispatch,
    isAlreadyInChart,
    isChartReady,
    onCombined,
    onFailed,
    questionOptions,
    store,
    unsupportedSources,
  ]);

  return null;
}
