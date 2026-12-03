import { fireEvent } from "@testing-library/react";
import { Suspense, useState, useTransition } from "react";

import { setupSearchEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import {
  clearEditor,
  getEditorText,
  getEditorView,
  openFormulaEditor,
  settle,
  typeText,
} from "metabase/metrics-viewer/pages/MetricsViewerPage/tests/setup";
import type {
  MetricDefinitionEntry,
  MetricsViewerFormulaEntity,
  SelectedMetric,
} from "metabase/metrics-viewer/types";
import { defer } from "metabase/utils/promise";

import {
  createMetricMetadata,
  createMockNormalizedMetric,
  setupDefinition,
} from "../../../utils/__tests__/test-helpers";

import { MetricSearchInput } from "./MetricSearchInput";

jest.unmock("@uiw/react-codemirror");

describe("MetricSearchInput", () => {
  it.each(["run handler", "metric names", "metric definitions"])(
    "uses the committed %s when running the visible formula",
    async (scenario) => {
      setupSearchEndpoints([]);
      const renderingReplacement = defer<void>();
      const replacementReady = defer<void>();
      const onCurrentRun = jest.fn<
        void,
        [MetricsViewerFormulaEntity[], Map<number, number>?]
      >();
      const onReplacementRun = jest.fn<
        void,
        [MetricsViewerFormulaEntity[], Map<number, number>?]
      >();
      const onRemoveMetric = jest.fn<void, [number, "metric" | "measure"]>();
      const metric = createMockNormalizedMetric({ id: 1, name: "Revenue" });
      const costs = createMockNormalizedMetric({ id: 2, name: "Costs" });
      const metadata = createMetricMetadata([metric, costs]);
      const entry: MetricDefinitionEntry = {
        id: "metric:1",
        type: "metric",
        definition: setupDefinition(metadata, metric.id),
      };
      const costsEntry: MetricDefinitionEntry = {
        id: "metric:2",
        type: "metric",
        definition: setupDefinition(metadata, costs.id),
      };
      const entries =
        scenario === "metric definitions" ? [entry, costsEntry] : [entry];
      const definitions = Object.fromEntries(
        entries.map((item) => [item.id, item]),
      );
      const selectedMetrics: SelectedMetric[] = entries.map(({ id }) =>
        id === "metric:1"
          ? { id: 1, sourceType: "metric", name: "Revenue" }
          : { id: 2, sourceType: "metric", name: "Costs" },
      );
      const nextDefinitions =
        scenario === "metric names" ? {} : { [entry.id]: entry };

      function Pending(): never {
        renderingReplacement.resolve();
        throw replacementReady.promise;
      }

      function Viewer() {
        const [replacement, setReplacement] = useState(false);
        const [, startTransition] = useTransition();
        return (
          <>
            <MetricSearchInput
              definitions={replacement ? nextDefinitions : definitions}
              formulaEntities={entries}
              activeDimensionBreakout={null}
              onFormulaEntitiesChange={
                replacement && scenario === "run handler"
                  ? onReplacementRun
                  : onCurrentRun
              }
              selectedMetrics={selectedMetrics}
              metricColors={{}}
              onAddMetric={() => {}}
              onRemoveMetric={onRemoveMetric}
              onSwapMetric={() => {}}
              onSetBreakout={() => {}}
            />
            {replacement && <Pending />}
            <button onClick={() => startTransition(() => setReplacement(true))}>
              Load replacement
            </button>
          </>
        );
      }

      renderWithProviders(
        <Suspense fallback="Loading">
          <Viewer />
        </Suspense>,
      );
      await openFormulaEditor();
      if (scenario !== "run handler") {
        await clearEditor();
        await typeText("Revenue + 1");
      } else {
        await typeText(" + 1");
      }
      expect(getEditorText()).toBe("Revenue + 1");
      expect(screen.getByRole("button", { name: /Run$/ })).toBeEnabled();
      fireEvent.click(screen.getByRole("button", { name: "Load replacement" }));
      await renderingReplacement.promise;
      fireEvent.keyDown(getEditorView().contentDOM, {
        key: "Enter",
        code: "Enter",
      });
      await settle();

      expect(onCurrentRun).toHaveBeenCalledTimes(1);
      expect(onReplacementRun).not.toHaveBeenCalled();
      const expectedRemovals =
        scenario === "metric definitions" ? [[2, "metric"]] : [];
      expect(onRemoveMetric.mock.calls).toEqual(expectedRemovals);
    },
  );
});
