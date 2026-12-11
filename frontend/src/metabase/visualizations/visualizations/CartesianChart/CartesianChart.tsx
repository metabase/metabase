/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import type { EChartsType } from "echarts/core";
import React, {
  type MouseEvent,
  useCallback,
  useMemo,
  useRef,
  useState,
} from "react";

import { isWebkit } from "metabase/utils/browser";
import { ChartRenderingErrorBoundary } from "metabase/visualizations/components/ChartRenderingErrorBoundary";
import { DataPointsVisiblePopover } from "metabase/visualizations/components/DataPointsVisiblePopover/DataPointsVisiblePopover";
import { ResponsiveEChartsRenderer } from "metabase/visualizations/components/EChartsRenderer";
import { GoalResolvingState } from "metabase/visualizations/components/GoalResolvingState";
import { LegendCaption } from "metabase/visualizations/components/legend/LegendCaption";
import { useLegendHiddenSeries } from "metabase/visualizations/hooks/use-legend-hidden-series";
import { useReportGoalWarning } from "metabase/visualizations/hooks/use-report-goal-warning";
import { useResolvedGoalSettings } from "metabase/visualizations/hooks/use-resolved-goal-settings";
import { useTimelineEvents } from "metabase/visualizations/hooks/use-timeline-events";
import type { VisualizationProps } from "metabase/visualizations/types";
import {
  CartesianChartLegendLayout,
  CartesianChartRoot,
} from "metabase/visualizations/visualizations/CartesianChart/CartesianChartLayout";
import type { CartesianHoveredObject } from "metabase/visualizations/visualizations/CartesianChart/types";
import { useChartEvents } from "metabase/visualizations/visualizations/CartesianChart/use-chart-events";
import {
  type TimelineEventGroup,
  getLegendItems,
  isRowChartSeries,
  useCartesianChartSeriesColorsClasses,
  useCloseTooltipOnScroll,
} from "metabase/viz-core";

import { TimelineEventsBand } from "./TimelineEventsBand";
import { useChartDebug } from "./use-chart-debug";
import { useModelsAndOption } from "./use-models-and-option";
import { useTimelineEventsHover } from "./use-timeline-events-hover";
import {
  getHoveredFromHighlighted,
  getSizeAdjustedSettings,
  redirectClipPathsToCopies,
} from "./utils";

function CartesianChartInner(props: VisualizationProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  // The width and height from props reflect the dimensions of the entire container which includes legend,
  // however, for correct ECharts option calculation we need to use the dimensions of the chart viewport
  const [chartSize, setChartSize] = useState({ width: 0, height: 0 });

  const {
    showAllLegendItems,
    hideLegend,
    rawSeries,
    settings: originalSettings,
    card,
    getHref,
    width: outerWidth,
    height: outerHeight,
    showTitle,
    headerIcon,
    actionButtons,
    isDashboard,
    isEditing,
    isVisualizer,
    isQueryBuilder,
    isVisualizerCard,
    isFullscreen,
    isMobile,
    gridSize,
    onChangeCardAndRun,
    onHoverChange,
    canToggleSeriesVisibility,
    titleMenuItems,
    onOpenTimelines,
    onSelectTimelineEvents,
    onDeselectTimelineEvents,
    onSeeAllEvents,
    onUpdateGoalWarning,
    selectedTimelineEventIds,
  } = props;

  const adjustedSettings = useMemo(
    () =>
      getSizeAdjustedSettings({
        settings: originalSettings,
        height: outerHeight,
        width: outerWidth,
        gridSize: isMobile ? undefined : gridSize, // mobile doesn't use the grid layout
      }),
    [originalSettings, outerHeight, outerWidth, isMobile, gridSize],
  );

  const {
    status: goalStatus,
    settings,
    errors: goalErrors,
  } = useResolvedGoalSettings(card, rawSeries[0].data, adjustedSettings);
  useReportGoalWarning(goalErrors.length > 0, onUpdateGoalWarning);

  const [hiddenSeries, toggleSeriesVisibility] = useLegendHiddenSeries<string>(
    settings["legend.position"],
  );

  // Row charts don't offer timeline events (UXW-4833).
  const { timelineEvents } = useTimelineEvents({
    ...props,
    settings,
    skip: isRowChartSeries(rawSeries),
  });

  const [hoveredTimelineEventGroup, setHoveredTimelineEventGroup] =
    useState<TimelineEventGroup | null>(null);

  const {
    chartModel,
    chartLayout,
    legendChart,
    timelineEventsModel,
    option,
    renderingContext,
  } = useModelsAndOption(
    {
      ...props,
      width: chartSize.width,
      height: chartSize.height,
      hiddenSeries,
      settings,
      timelineEvents,
    },
    containerRef,
    { width: outerWidth, height: outerHeight },
  );
  useChartDebug({ isQueryBuilder, rawSeries, option, chartModel });

  const chartRef = useRef<EChartsType>(undefined);
  // Mirror the ECharts instance into state so that effects depending on it
  // (e.g. brush setup) re-run once it becomes available. The renderer renders
  // nothing until ExplicitSize has measured it, which it does a tick after
  // mount, so `onInit` fires after the surrounding effects have already run and
  // a ref assignment alone would not re-trigger them.
  const [chartInstance, setChartInstance] = useState<EChartsType>();

  const description = settings["card.description"];

  const legendItems = useMemo(
    () => getLegendItems(chartModel.seriesModels, showAllLegendItems),
    [chartModel, showAllLegendItems],
  );
  const hasLegend = !hideLegend && legendItems.length > 0;

  const handleInit = useCallback(
    (chart: EChartsType) => {
      chartRef.current = chart;
      setChartInstance(chart);

      // HACK: Safari stops painting a series group when zrender replaces the shape of the clip path that the group
      // references, as it does on hover (metabase#51383, metabase#84165). The groups reference copies instead, which
      // are only ever updated in place. "rendered" fires after each redraw, before the browser paints it.
      // Waterfall was excluded when this workaround removed clipping, which waterfall needs (metabase#82032); the
      // current workaround keeps clipping, but has not been checked on a waterfall hover in Safari.
      if (isWebkit() && card.display !== "waterfall") {
        chart.getZr().on("rendered", () => {
          const svg = containerRef.current?.querySelector("svg");
          if (svg) {
            redirectClipPathsToCopies(svg);
          }
        });
      }
    },
    [card.display],
  );

  const handleToggleSeriesVisibility = useCallback(
    (event: MouseEvent, seriesIndex: number) => {
      const seriesModel = chartModel.seriesModels[seriesIndex];
      const willShowSeries = hiddenSeries.has(seriesModel.dataKey);
      const hasMoreVisibleSeries =
        chartModel.seriesModels.length - hiddenSeries.size > 1;
      if (hasMoreVisibleSeries || willShowSeries) {
        toggleSeriesVisibility(seriesModel.dataKey);
      }
    },
    [chartModel, hiddenSeries, toggleSeriesVisibility],
  );

  const hovered: CartesianHoveredObject | null = useMemo(() => {
    if (props.hovered) {
      return props.hovered;
    }
    if (props.highlighted) {
      return getHoveredFromHighlighted(
        props.highlighted,
        rawSeries,
        chartModel,
      );
    }
    return null;
  }, [props.hovered, props.highlighted, rawSeries, chartModel]);

  const { onSelectSeries, getSeriesHref, onOpenQuestion, eventHandlers } =
    useChartEvents(
      chartRef,
      containerRef,
      chartModel,
      option,
      renderingContext,
      hovered,
      { ...props, settings },
      chartInstance,
    );

  const handleResize = useCallback((width: number, height: number) => {
    setChartSize({ width, height });
  }, []);

  const timelineEventsXAxisIndex =
    chartLayout.panelHeight != null
      ? chartModel.seriesModels.filter((series) => series.visible).length - 1
      : 0;

  useTimelineEventsHover({
    chartRef,
    hoveredTimelineEventGroup,
    chartModel,
    chartLayout,
    option,
    timelineEventsModel,
    renderingContext,
    display: card.display,
    selectedTimelineEventIds,
  });

  // We can't navigate a user to a particular card from a visualizer viz,
  // so title selection is disabled in this case
  const canSelectTitle =
    !!onChangeCardAndRun &&
    (!isVisualizerCard || React.Children.count(titleMenuItems) === 1);

  const seriesColorsCss = useCartesianChartSeriesColorsClasses(
    chartModel,
    settings,
  );

  useCloseTooltipOnScroll(chartRef);

  return (
    <CartesianChartRoot
      isQueryBuilder={isQueryBuilder}
      className="CardVisualization"
    >
      {showTitle && (
        <LegendCaption
          title={settings["card.title"] ?? card.name}
          description={description}
          icon={headerIcon}
          actionButtons={actionButtons}
          hasInfoTooltip={!isDashboard || !isEditing}
          getHref={canSelectTitle ? getHref : undefined}
          onSelectTitle={
            canSelectTitle ? () => onOpenQuestion(card.id) : undefined
          }
          width={outerWidth}
          titleMenuItems={titleMenuItems}
        />
      )}
      {goalStatus === "resolving" ? (
        <GoalResolvingState />
      ) : (
        <CartesianChartLegendLayout
          isReversed={settings["legend.is_reversed"]}
          hasLegend={hasLegend}
          legendPosition={settings["legend.position"]}
          alwaysVisible={isVisualizer}
          items={legendItems}
          actionButtons={!showTitle ? actionButtons : undefined}
          hovered={hovered}
          isFullscreen={isFullscreen}
          isQueryBuilder={isQueryBuilder}
          fontFamily={renderingContext.fontFamily}
          measureText={renderingContext.measureText}
          onSelectSeries={onSelectSeries}
          getSeriesHref={getSeriesHref}
          onToggleSeriesVisibility={
            canToggleSeriesVisibility ? handleToggleSeriesVisibility : undefined
          }
          onHoverChange={onHoverChange}
          width={outerWidth}
          height={outerHeight}
          chart={legendChart}
        >
          <ResponsiveEChartsRenderer
            ref={containerRef}
            option={option}
            eventHandlers={eventHandlers}
            onResize={handleResize}
            onInit={handleInit}
          >
            <DataPointsVisiblePopover
              isDashboard={isDashboard}
              isVisualizer={isVisualizer}
              chartInstance={chartInstance}
            />
            <TimelineEventsBand
              chartInstance={chartInstance}
              chartSize={chartSize}
              timelineEventsModel={timelineEventsModel}
              chartLayout={chartLayout}
              xAxisIndex={timelineEventsXAxisIndex}
              selectedTimelineEventIds={selectedTimelineEventIds}
              onGroupHover={setHoveredTimelineEventGroup}
              onOpenTimelines={onOpenTimelines}
              onSelectTimelineEvents={onSelectTimelineEvents}
              onDeselectTimelineEvents={onDeselectTimelineEvents}
              onSeeAllEvents={onSeeAllEvents}
            />
          </ResponsiveEChartsRenderer>
        </CartesianChartLegendLayout>
      )}
      {seriesColorsCss}
    </CartesianChartRoot>
  );
}

export function CartesianChart(props: VisualizationProps) {
  return (
    <ChartRenderingErrorBoundary onRenderError={props.onRenderError}>
      <CartesianChartInner {...props} />
    </ChartRenderingErrorBoundary>
  );
}
