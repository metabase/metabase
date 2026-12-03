import { renderHook } from "@testing-library/react";
import type { EChartsOption } from "echarts";
import { init } from "echarts/core";
import { useEffect, useMemo } from "react";

import {
  createMockCartesianChartModel,
  createMockChartContext,
  createMockChartLayout,
} from "__support__/echarts";
import { act } from "__support__/ui";
import {
  EMPTY_TIMELINE_SELECTION_SERIES,
  type TimelineEventGroup,
  registerEChartsModules,
} from "metabase/viz-core";
import type { TimelineEventId } from "metabase-types/api";
import { createMockTimelineEvent } from "metabase-types/api/mocks";

import { useTimelineEventsHover } from "./use-timeline-events-hover";

registerEChartsModules();

const firstGroup: TimelineEventGroup = {
  date: "2025-01-01T00:00:00Z",
  events: [createMockTimelineEvent({ id: 1 })],
};
const secondGroup: TimelineEventGroup = {
  date: "2025-02-01T00:00:00Z",
  events: [createMockTimelineEvent({ id: 2 })],
};

const chartModel = createMockCartesianChartModel();
const chartLayout = createMockChartLayout();
const renderingContext = createMockChartContext({ getColor: () => "#666" });
const timelineEventsModel = [firstGroup, secondGroup].map((group) => ({
  date: group.date,
  groups: [group],
}));

interface SetupOpts {
  hoveredTimelineEventGroup: TimelineEventGroup | null;
  selectedTimelineEventIds: TimelineEventId[];
}

function setup(initialProps: SetupOpts) {
  const chart = init(document.createElement("div"), null, {
    renderer: "svg",
    width: 400,
    height: 300,
  });
  const chartRef = { current: chart };
  const { rerender, unmount } = renderHook(
    ({ hoveredTimelineEventGroup, selectedTimelineEventIds }: SetupOpts) => {
      const option = useMemo<EChartsOption>(
        () => ({
          xAxis: {
            type: "category",
            data: [firstGroup.date, secondGroup.date],
          },
          yAxis: { type: "value" },
          series: [
            {
              ...EMPTY_TIMELINE_SELECTION_SERIES,
              markLine: {
                data: selectedTimelineEventIds.map((id) => ({
                  xAxis: id === 1 ? firstGroup.date : secondGroup.date,
                })),
              },
            },
          ],
        }),
        [selectedTimelineEventIds],
      );
      useEffect(() => {
        chart.setOption(option, true);
      }, [option]);
      useTimelineEventsHover({
        chartRef,
        chartModel,
        chartLayout,
        renderingContext,
        option,
        timelineEventsModel,
        display: "line",
        hoveredTimelineEventGroup,
        selectedTimelineEventIds,
      });
    },
    { initialProps },
  );

  return { chart, rerender, unmount };
}

it("keeps the new selection when an earlier hover finishes clearing", () => {
  jest.useFakeTimers();
  const { chart, rerender, unmount } = setup({
    hoveredTimelineEventGroup: secondGroup,
    selectedTimelineEventIds: [1],
  });
  try {
    act(() => jest.advanceTimersByTime(100));
    expect(chart.getOption()).toMatchObject({
      series: [
        {
          markLine: {
            data: [{ xAxis: firstGroup.date }, { xAxis: secondGroup.date }],
          },
        },
      ],
    });

    rerender({
      hoveredTimelineEventGroup: null,
      selectedTimelineEventIds: [1],
    });
    rerender({
      hoveredTimelineEventGroup: null,
      selectedTimelineEventIds: [2],
    });

    act(() => jest.advanceTimersByTime(100));
    expect(chart.getOption()).toMatchObject({
      series: [{ markLine: { data: [{ xAxis: secondGroup.date }] } }],
    });
  } finally {
    unmount();
    chart.dispose();
    jest.useRealTimers();
  }
});
