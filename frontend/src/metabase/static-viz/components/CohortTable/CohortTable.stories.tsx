import type { StoryFn } from "@storybook/react";

import { createStaticRenderingContext } from "metabase/static-viz/lib/rendering-context";

import { StaticVisualization } from "../StaticVisualization";
import type { StaticChartProps } from "../StaticVisualization/types";

import {
  createDailySeries,
  createGroupSeries,
  createWeeklySeries,
} from "./stories-data";

export default {
  title: "Viz/Static Viz/CohortTable",
  component: StaticVisualization,
};

const Template: StoryFn<StaticChartProps> = (args) => (
  <StaticVisualization {...args} />
);

const renderingContext = createStaticRenderingContext();

export const Default = {
  render: Template,
  args: { rawSeries: createWeeklySeries(6), renderingContext },
};

export const Counts = {
  render: Template,
  args: {
    rawSeries: createWeeklySeries(6, { "cohort.value_format": "counts" }),
    renderingContext,
  },
};

export const ColorScalePerColumn = {
  render: Template,
  args: {
    rawSeries: createWeeklySeries(6, { "cohort.color_scale": "column" }),
    renderingContext,
  },
};

export const CustomColorWithoutInitialCount = {
  render: Template,
  args: {
    rawSeries: createWeeklySeries(6, {
      "cohort.color": "#88BF4D",
      "cohort.show_initial_count": false,
    }),
    renderingContext,
  },
};

export const Groups = {
  render: Template,
  args: { rawSeries: createGroupSeries(), renderingContext },
};

export const MorePeriodsThanFit = {
  render: Template,
  args: { rawSeries: createWeeklySeries(16), renderingContext },
};

export const ManyCohorts = {
  render: Template,
  args: { rawSeries: createDailySeries(40), renderingContext },
};

export const FitWithinBounds = {
  render: Template,
  args: {
    rawSeries: createWeeklySeries(16),
    renderingContext,
    width: 900,
    height: 260,
    fitWithinBounds: true,
  },
};

export const NarrowBox = {
  render: Template,
  args: {
    rawSeries: createWeeklySeries(16),
    renderingContext,
    width: 254,
    height: 180,
    fitWithinBounds: true,
  },
};

export const Watermark = {
  render: Template,
  args: {
    rawSeries: createWeeklySeries(6),
    renderingContext,
    hasDevWatermark: true,
  },
};
