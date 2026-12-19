import { createRef } from "react";

import { act } from "__support__/ui";
import type {
  ComputedVisualizationSettings,
  PieChartFormatters,
  PieChartModel,
  SliceTreeNode,
} from "metabase/viz-core";
import { createMockColumn } from "metabase-types/api/mocks";

import { getTooltipOption } from "./tooltip";

const regionColumn = createMockColumn({
  name: "REGION",
  display_name: "Region",
  base_type: "type/Text",
});

const countColumn = createMockColumn({
  name: "count",
  display_name: "Count",
  base_type: "type/Integer",
});

function createSliceNode(key: string, rawValue: number): SliceTreeNode {
  return {
    key,
    name: key,
    value: rawValue,
    rawValue,
    normalizedPercentage: 0.5,
    visible: true,
    color: "#509EE3",
    startAngle: 0,
    endAngle: 0,
    children: new Map(),
    column: regionColumn,
    rowIndex: 0,
    isOther: false,
    includeInLegend: true,
  };
}

function createChartModel(): PieChartModel {
  return {
    sliceTree: new Map([
      ["North", createSliceNode("North", 60)],
      ["South", createSliceNode("South", 40)],
    ]),
    total: 100,
    numRings: 1,
    colDescs: {
      metricDesc: { index: 1, column: countColumn },
      dimensionDesc: { index: 0, column: regionColumn },
    },
  };
}

const formatters: PieChartFormatters = {
  formatMetric: (value: unknown) => String(value),
  formatPercent: (value: unknown) => `${Number(value) * 100}%`,
};

function getTooltipHtml(settings?: ComputedVisualizationSettings) {
  const option = getTooltipOption(
    createChartModel(),
    formatters,
    createRef<HTMLDivElement>(),
    settings,
  );
  // `formatter` is typed as a string or callback union; `getTooltipOption`
  // always sets a callback, and the test passes only the params it reads.
  const formatter = option.formatter as (params: unknown) => string;

  // The formatter renders through `createRoot` and `flushSync`, so the render
  // belongs inside act().
  let html = "";
  act(() => {
    html = formatter({ dataIndex: 0, name: "North" });
  });

  return html;
}

describe("getTooltipOption", () => {
  it("renders the user-defined column title in the tooltip of a top-level slice (#71974)", () => {
    const settings: ComputedVisualizationSettings = {
      column: () => ({ column_title: "Sales region" }),
    };

    const html = getTooltipHtml(settings);

    expect(html).toContain("Sales region");
    expect(html).not.toContain(">Region<");
  });

  it("renders the column display name when no column title is set (#71974)", () => {
    const html = getTooltipHtml({ column: () => ({}) });

    expect(html).toContain("Region");
    expect(html).not.toContain("Sales region");
  });
});
