import { useCallback, useMemo } from "react";

import { useDispatch, useSelector } from "metabase/redux";
import {
  type Widget,
  extendCardWithDashcardSettings,
  extractRemappings,
  getComputedSettingsForSeries,
  getSettingsWidgetsForSeries,
  getVisualizationTransformed,
} from "metabase/viz-core";
import type {
  CardId,
  QuestionDashboardCard,
  RawSeries,
  VisualizationSettings,
} from "metabase-types/api";

import { onUpdateDashCardVisualizationSettings } from "../../actions/core";
import { getDashcardData } from "../../selectors";

import {
  updateStandaloneDashCard,
  useStandaloneCard,
} from "./standalone-cards";

const NO_WIDGETS: Widget[] = [];

/**
 * PROTOTYPE: everything the Display tab needs to know about a dashboard card's chart, and the way
 * to change it. Display settings are kept on the dashboard card, so the question behind the card
 * keeps its own, and they survive a change of the card's data.
 */
export function useCardDisplay(dashcard: QuestionDashboardCard) {
  const dispatch = useDispatch();
  // PROTOTYPE: a standalone card, e.g. a chart in a document, keeps its results and settings
  // outside the dashboard
  const standaloneCard = useStandaloneCard(dashcard.id);
  const dashboardData = useSelector((state) =>
    getDashcardData(state, dashcard.id),
  );
  const dashcardData = standaloneCard?.data ?? dashboardData;
  const isStandalone = standaloneCard != null;
  const dataset = dashcardData?.[dashcard.card.id] ?? null;

  /** The card's own settings with the dashboard card's on top, as stored. */
  const storedSettings = useMemo(
    () =>
      extendCardWithDashcardSettings(
        dashcard.card,
        dashcard.visualization_settings,
      ).visualization_settings,
    [dashcard.card, dashcard.visualization_settings],
  );

  /** The chart's series, or `null` until the card has results. */
  const series = useMemo(() => {
    if (dataset?.data == null || dataset.error != null) {
      return null;
    }
    // the card's other series: each is a question of its own, with its own results
    const otherSeries = (dashcard.series ?? []).flatMap((card) => {
      const seriesDataset = dashcardData?.[card.id];
      return seriesDataset?.data == null || seriesDataset.error != null
        ? []
        : [{ ...seriesDataset, card }];
    });
    const rawSeries: RawSeries = [
      {
        ...dataset,
        card: { ...dashcard.card, visualization_settings: storedSettings },
      },
      ...otherSeries,
    ];
    return getVisualizationTransformed(extractRemappings(rawSeries)).series;
  }, [dataset, dashcardData, dashcard.card, dashcard.series, storedSettings]);

  /** Every setting with its value, defaults included. */
  const settings = useMemo(
    () => getComputedSettingsForSeries(series),
    [series],
  );

  const widgets = useMemo(() => {
    const allWidgets =
      series == null
        ? NO_WIDGETS
        : getSettingsWidgetsForSeries(series, () => undefined, true);
    return new Map(
      allWidgets
        .filter((widget) => !widget.hidden)
        .map((widget) => [widget.id, widget]),
    );
  }, [series]);

  /** Whether the chart, with its current data, has the setting `id`. */
  const has = useCallback((id: string) => widgets.has(id), [widgets]);

  const update = useCallback(
    (change: VisualizationSettings) => {
      if (isStandalone) {
        updateStandaloneDashCard(dashcard.id, {
          visualization_settings: {
            ...dashcard.visualization_settings,
            ...change,
          },
        });
      } else {
        dispatch(onUpdateDashCardVisualizationSettings(dashcard.id, change));
      }
    },
    [dispatch, dashcard.id, dashcard.visualization_settings, isStandalone],
  );

  return { dataset, series, settings, storedSettings, widgets, has, update };
}

export type CardDisplay = ReturnType<typeof useCardDisplay>;

/** The color each of the chart's series has, by the id of the question it comes from. */
export function getSeriesColors({ series, settings }: CardDisplay) {
  const colors = new Map<CardId, string>();
  series?.forEach((single) => {
    const color = settings.series?.(single)?.color;
    const cardId = single.card.id;
    if (color != null && cardId != null && !colors.has(cardId)) {
      colors.set(cardId, color);
    }
  });
  return colors;
}
