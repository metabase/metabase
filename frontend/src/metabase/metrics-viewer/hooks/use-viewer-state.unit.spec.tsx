import fetchMock from "fetch-mock";
import { Suspense, useState, useTransition } from "react";

import { act, fireEvent, renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import type { Metric } from "metabase-types/api";

import {
  DEFAULT_METRICS,
  ORDERS_METRIC,
  setupEndpoints,
} from "../pages/MetricsViewerPage/tests/setup";
import { createMetricSourceId } from "../utils/source-ids";

import { useViewerState } from "./use-viewer-state";

describe("useViewerState", () => {
  it("initializes the visible metric's breakout when metadata arrives during a suspended removal", async () => {
    setupEndpoints({
      metrics: DEFAULT_METRICS.filter(({ id }) => id !== ORDERS_METRIC.id),
    });
    const metricResponse = defer<Metric>();
    const requestedMetric = defer<void>();
    fetchMock.get(`path:/api/metric/${ORDERS_METRIC.id}`, () => {
      requestedMetric.resolve();
      return metricResponse.promise;
    });
    const renderingRemoval = defer<void>();
    const removalReady = defer<void>();
    const id = createMetricSourceId(ORDERS_METRIC.id);

    function Pending(): never {
      renderingRemoval.resolve();
      throw removalReady.promise;
    }

    function Viewer() {
      const viewer = useViewerState();
      const [, startTransition] = useTransition();
      const [remove, setRemove] = useState(false);
      const addMetric = () => {
        viewer.addMetric({
          id: ORDERS_METRIC.id,
          name: ORDERS_METRIC.name,
          sourceType: "metric",
        });
        viewer.setFormulaEntities([{ id, type: "metric", definition: null }]);
      };
      return (
        <>
          <button onClick={addMetric}>Add orders metric</button>
          <button
            onClick={() =>
              startTransition(() => {
                setRemove(true);
                viewer.setFormulaEntities([]);
              })
            }
          >
            Remove orders metric
          </button>
          {viewer.definitions[id]?.definition && (
            <p>Orders metadata available</p>
          )}
          <p>{viewer.activeDimensionBreakout?.label ?? "No breakout"}</p>
          {remove && <Pending />}
        </>
      );
    }

    renderWithProviders(
      <Route
        path="/explore"
        element={
          <Suspense fallback="Loading">
            <Viewer />
          </Suspense>
        }
      />,
      { withRouter: true, initialRoute: "/explore" },
    );
    fireEvent.click(screen.getByRole("button", { name: "Add orders metric" }));
    await requestedMetric.promise;
    expect(screen.getByText("No breakout")).toBeVisible();
    fireEvent.click(
      screen.getByRole("button", { name: "Remove orders metric" }),
    );
    await renderingRemoval.promise;
    await act(async () => metricResponse.resolve(ORDERS_METRIC));
    expect(await screen.findByText("Orders metadata available")).toBeVisible();
    expect(screen.queryByText("No breakout")).not.toBeInTheDocument();
  });
});
