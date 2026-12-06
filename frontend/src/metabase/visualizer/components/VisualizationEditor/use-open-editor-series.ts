import { skipToken } from "@reduxjs/toolkit/query";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { useGetCardDimensionOptionsQuery } from "metabase/api";
import { useDispatch, useSelector } from "metabase/redux";
import {
  getUsedDataSources,
  getVisualizationTitle,
  getVisualizationType,
} from "metabase/visualizer/selectors";
import { canEditorAddSeries } from "metabase/visualizer/utils";
import {
  addDataSource,
  groupAndAddQuestion,
} from "metabase/visualizer/visualizer.slice";
import type { CardId } from "metabase-types/api";

import { useSeriesData } from "./SeriesManager";
import {
  getCardAxis,
  getSharedGroupingColumn,
  isNumberChart,
} from "./card-axis";

/** If a question can be added to the chart in the open editor, and why not */
export type EditorSeriesStatus =
  | { state: "checking" }
  | { state: "can-add" }
  | { state: "blocked"; reason: string };

/**
 * PROTOTYPE: the chart in the visualization editor that is open now, as a
 * target for questions from the "Add questions" sidebar. It tells if each of
 * `cardIds` can be added to the chart as a series, with the same rules as
 * "Add series" in the editor, and adds one.
 * `isOpen` is false when no editor is open.
 */
export function useOpenEditorSeries(cardIds: CardId[]) {
  const dispatch = useDispatch();
  const dataSources = useSelector(getUsedDataSources);
  const display = useSelector(getVisualizationType);
  // the computed settings give the title with no type
  const rawTitle: unknown = useSelector(getVisualizationTitle);
  const title = typeof rawTitle === "string" ? rawTitle : undefined;
  const {
    isLoading,
    orderedSources,
    dimensionOverrides,
    optionsByCard,
    axis: seriesAxis,
    unsupportedSources,
  } = useSeriesData();

  const isOpen = dataSources.length > 0;
  const canTakeSeries = display != null && canEditorAddSeries(display);
  const mainSource = orderedSources[0];
  const mainOptions = mainSource
    ? optionsByCard[mainSource.sourceId]
    : undefined;
  // As in QuestionCombiner: the axis from the main question's grouping when
  // the chart's data isn't loaded yet
  const axis =
    seriesAxis ??
    (mainSource
      ? getCardAxis(mainOptions, dimensionOverrides[mainSource.id])
      : null);

  const usedCardIds = useMemo(
    () => dataSources.map((source) => source.sourceId),
    [dataSources],
  );
  const candidateIds = useMemo(
    () => cardIds.filter((cardId) => !usedCardIds.includes(cardId)),
    [cardIds, usedCardIds],
  );
  const candidateOptions = useGetCardDimensionOptionsQuery(
    isOpen && canTakeSeries && axis && candidateIds.length > 0
      ? { card_ids: candidateIds, axis }
      : skipToken,
  );

  // A number chart of one question has no x-axis. A question can join it when
  // the two share a dimension: the number is grouped by it first.
  const isNumber = isNumberChart(display) && dataSources.length === 1;
  const candidateColumns = useGetCardDimensionOptionsQuery(
    isOpen && isNumber && candidateIds.length > 0
      ? { card_ids: candidateIds, include_columns: true }
      : skipToken,
  );
  const getSharedColumn = useCallback(
    (cardId: CardId) =>
      getSharedGroupingColumn(mainOptions, candidateColumns.data?.[cardId]),
    [candidateColumns.data, mainOptions],
  );

  // Why no question can be added to the chart, if so
  const blockedReason = !isOpen
    ? undefined
    : !canTakeSeries && !isNumber
      ? t`This type of chart can't show more than one series.`
      : !isNumber && !axis && !isLoading && mainOptions != null
        ? unsupportedSources.length > 0
          ? t`This chart can't take another series, because ${unsupportedSources
              .map((source) => source.name)
              .join(", ")} can't be regrouped.`
          : t`This chart has no x-axis that another question can share.`
        : undefined;

  const getStatus = useCallback(
    (cardId: CardId): EditorSeriesStatus => {
      if (blockedReason) {
        return { state: "blocked", reason: blockedReason };
      }
      if (usedCardIds.includes(cardId)) {
        return { state: "blocked", reason: t`Already in this chart` };
      }
      if (isNumber) {
        if (!candidateColumns.data?.[cardId] || !mainOptions) {
          return { state: "checking" };
        }
        return getSharedColumn(cardId)
          ? { state: "can-add" }
          : {
              state: "blocked",
              reason: t`No dimension in common with this chart`,
            };
      }
      const options = candidateOptions.data?.[cardId];
      if (!options) {
        return { state: "checking" };
      }
      if (!options.supported) {
        return { state: "blocked", reason: options.reason };
      }
      if (!options.axis || options.axis.status === "incompatible") {
        return {
          state: "blocked",
          reason: options.axis?.reason ?? t`Can't use the x-axis of this chart`,
        };
      }
      return { state: "can-add" };
    },
    [
      blockedReason,
      candidateColumns.data,
      candidateOptions.data,
      getSharedColumn,
      isNumber,
      mainOptions,
      usedCardIds,
    ],
  );

  const addSeries = useCallback(
    (cardId: CardId) => {
      const column = isNumber ? getSharedColumn(cardId) : null;
      if (isNumber && column && mainSource) {
        dispatch(
          groupAndAddQuestion({
            numberCardId: mainSource.sourceId,
            column,
            cardId,
          }),
        );
        return;
      }
      const options = candidateOptions.data?.[cardId];
      const match = options?.supported ? options.axis : undefined;
      if (!match || match.status === "incompatible") {
        return;
      }
      dispatch(
        addDataSource({
          id: `card:${cardId}`,
          dimensionOverride:
            match.status === "regroup" ? match.override : undefined,
        }),
      );
    },
    [candidateOptions.data, dispatch, getSharedColumn, isNumber, mainSource],
  );

  return { isOpen, title, blockedReason, getStatus, addSeries };
}
