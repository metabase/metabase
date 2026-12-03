import { screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import { renderWithProviders } from "__support__/ui";
import type { DimensionPillBarItem } from "metabase/metrics-viewer/components/DimensionPillBar";
import { MetricsViewerProvider } from "metabase/metrics-viewer/context";
import { createMockMetricsViewerResult } from "metabase/metrics-viewer/test-utils";
import type {
  MetricsViewerDimensionBreakoutState,
  MetricsViewerFormulaEntity,
} from "metabase/metrics-viewer/types/viewer-state";
import { buildSeries } from "metabase/metrics-viewer/utils/series";
import type Visualization from "metabase/visualizations/components/Visualization";
import { createMockColumn, createMockDataset } from "metabase-types/api/mocks";
import { createMockSingleSeries } from "metabase-types/api/mocks/series";

import { MetricsViewerVisualization } from "./MetricsViewerVisualization";

jest.mock("metabase/visualizations/components/Visualization", () => ({
  __esModule: true,
  default: ({
    rawSeries,
  }: Pick<ComponentProps<typeof Visualization>, "rawSeries">) => {
    const name = rawSeries?.[0]?.card.name;
    return (
      <details data-testid="visualization">
        <summary>{name} map controls</summary>
        <p>Inspect {name}</p>
      </details>
    );
  },
}));

const dimensionBreakout: MetricsViewerDimensionBreakoutState = {
  id: "location",
  type: "geo",
  label: "State",
  display: "map",
  dimensionMapping: {},
  projectionConfig: {},
};

const stateColumn = createMockColumn({
  name: "STATE",
  display_name: "State",
  base_type: "type/State",
});

const metricColumn = createMockColumn({
  name: "COUNT",
  display_name: "Count",
  base_type: "type/Integer",
});

function createMapSeries(id: number, name: string) {
  return createMockSingleSeries(
    { id, name, display: "map" },
    {
      data: {
        cols: [stateColumn, metricColumn],
        rows: [["CA", 1]],
      },
    },
  );
}

describe("MetricsViewerVisualization", () => {
  it("keeps open map controls with their formula when split charts reorder", async () => {
    const orders: MetricsViewerFormulaEntity = {
      type: "expression",
      id: "expression:orders",
      name: "Orders",
      tokens: [],
    };
    const revenue: MetricsViewerFormulaEntity = {
      type: "expression",
      id: "expression:revenue",
      name: "Revenue",
      tokens: [],
    };
    const dataset = createMockDataset({
      data: createMapSeries(100, "Map").data,
    });

    function renderCharts(formulaEntities: MetricsViewerFormulaEntity[]) {
      const charts = buildSeries({
        formulaEntities,
        definitions: {},
        resultsByEntityIndex: new Map(
          formulaEntities.map((_, index) => [index, dataset]),
        ),
        display: "map",
        sourceBreakoutColors: {},
      });
      return (
        <MetricsViewerProvider
          value={createMockMetricsViewerResult({
            formulaEntities,
            activeDimensionBreakout: dimensionBreakout,
            ...charts,
          })}
        >
          <MetricsViewerVisualization />
        </MetricsViewerProvider>
      );
    }

    const { rerender } = renderWithProviders(renderCharts([orders, revenue]));
    await userEvent.click(screen.getByText("Orders map controls"));
    expect(screen.getByText("Inspect Orders")).toBeVisible();

    rerender(renderCharts([revenue, orders]));
    expect(screen.getByText("Inspect Orders")).toBeVisible();
    expect(screen.getByText("Inspect Revenue")).not.toBeVisible();
  });

  it("renders column labels below each split map chart", () => {
    const firstLabel: DimensionPillBarItem = {
      type: "metric",
      slotIndex: 0,
      label: "Customer State",
      icon: "pinmap",
      availableOptions: [],
    };
    const secondLabel: DimensionPillBarItem = {
      type: "metric",
      slotIndex: 1,
      label: "Delivery State",
      icon: "pinmap",
      availableOptions: [],
    };

    const chartColumnLabelsByEntityIndex = new Map([
      [0, firstLabel],
      [1, secondLabel],
    ]);

    const metricsViewerResult = createMockMetricsViewerResult({
      series: [createMapSeries(100, "Orders"), createMapSeries(200, "ARR")],
      definitions: {},
      formulaEntities: [],
      metricSlots: [],
      activeDimensionBreakout: dimensionBreakout,
      cardIdToEntityIndex: { 100: 0, 200: 1 },
      queriesAreLoading: false,
      queriesError: null,
    });

    renderWithProviders(
      <MetricsViewerProvider value={metricsViewerResult}>
        <MetricsViewerVisualization
          chartColumnLabelsByEntityIndex={chartColumnLabelsByEntityIndex}
        />
      </MetricsViewerProvider>,
    );

    expect(screen.getAllByTestId("visualization")).toHaveLength(2);
    expect(screen.getByText("Customer State")).toBeInTheDocument();
    expect(screen.getByText("Delivery State")).toBeInTheDocument();
  });
});
