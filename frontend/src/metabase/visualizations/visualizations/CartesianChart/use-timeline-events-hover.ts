import { useDebouncedCallback } from "@mantine/hooks";
import type { EChartsOption } from "echarts";
import type { EChartsType } from "echarts/core";
import { useEffect, useRef } from "react";

import {
  type BaseCartesianChartModel,
  type ChartLayout,
  EMPTY_TIMELINE_SELECTION_SERIES,
  type RenderingContext,
  type TimelineEventGroup,
  type TimelineEventsModel,
  getTimelineSelectionSeries,
} from "metabase/viz-core";
import type { TimelineEventId } from "metabase-types/api";

import { getClosestDatumIndex, getDataSeriesEChartsIndices } from "./utils";

const MARKER_LINE_UPDATE_DELAY_MS = 100;

interface UseTimelineEventsHoverParams {
  chartRef: React.MutableRefObject<EChartsType | undefined>;
  hoveredTimelineEventGroup: TimelineEventGroup | null;
  chartModel: BaseCartesianChartModel;
  chartLayout: ChartLayout;
  option: EChartsOption;
  timelineEventsModel: TimelineEventsModel | null;
  renderingContext: RenderingContext;
  display: string;
  selectedTimelineEventIds?: TimelineEventId[];
}

// Reflects the hovered timeline event group on the chart: highlights the
// closest data point and draws the marker line at the group's date.
export function useTimelineEventsHover({
  chartRef,
  hoveredTimelineEventGroup,
  chartModel,
  chartLayout,
  option,
  timelineEventsModel,
  renderingContext,
  display,
  selectedTimelineEventIds,
}: UseTimelineEventsHoverParams) {
  const needsMarkerRestoreRef = useRef(false);

  const applyMarkerLineDebounced = useDebouncedCallback(
    (applyMarkerLine: () => void) => applyMarkerLine(),
    MARKER_LINE_UPDATE_DELAY_MS,
  );

  useEffect(() => {
    const chart = chartRef.current;
    if (chart == null || hoveredTimelineEventGroup == null) {
      return;
    }

    const dataIndex = getClosestDatumIndex(
      chartModel.transformedDataset,
      hoveredTimelineEventGroup.date,
    );
    const seriesIndices = getDataSeriesEChartsIndices(
      chartModel.seriesModels,
      option,
    );
    const hasHighlight = dataIndex >= 0 && seriesIndices.length > 0;

    if (hasHighlight) {
      seriesIndices.forEach((seriesIndex) => {
        chart.dispatchAction({
          type: "highlight",
          seriesIndex,
          // ECharts quirk: with a scalar dataIndex the highlight action blurs
          // the chart without emphasizing the datum
          dataIndex: [dataIndex],
        });
      });
    }

    return () => {
      if (hasHighlight && !chart.isDisposed()) {
        seriesIndices.forEach((seriesIndex) => {
          chart.dispatchAction({
            type: "downplay",
            seriesIndex,
            dataIndex: [dataIndex],
          });
        });
      }
    };
  }, [chartRef, hoveredTimelineEventGroup, chartModel, option]);

  useEffect(() => {
    const chart = chartRef.current;
    if (chart == null || display === "bar" || timelineEventsModel == null) {
      needsMarkerRestoreRef.current = false;
      return;
    }

    const isHovering = hoveredTimelineEventGroup != null;
    if (!isHovering && !needsMarkerRestoreRef.current) {
      return;
    }

    needsMarkerRestoreRef.current = true;
    const eventIds = [
      ...new Set([
        ...(selectedTimelineEventIds ?? []),
        ...(hoveredTimelineEventGroup?.events.map((event) => event.id) ?? []),
      ]),
    ];
    applyMarkerLineDebounced(() => {
      if (!chart.isDisposed()) {
        const series = getTimelineSelectionSeries(
          timelineEventsModel,
          eventIds,
          chartModel,
          chartLayout,
          renderingContext,
        );
        chart.setOption({
          series: [series ?? EMPTY_TIMELINE_SELECTION_SERIES],
        });
      }
      needsMarkerRestoreRef.current = isHovering;
    });

    return () => applyMarkerLineDebounced.cancel();
  }, [
    chartRef,
    hoveredTimelineEventGroup,
    selectedTimelineEventIds,
    chartModel,
    option,
    timelineEventsModel,
    chartLayout,
    renderingContext,
    display,
    applyMarkerLineDebounced,
  ]);
}
