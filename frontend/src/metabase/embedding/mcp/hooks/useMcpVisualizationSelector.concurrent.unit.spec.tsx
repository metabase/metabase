import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import { getSensibleVisualizations } from "metabase/viz-core";
import Question from "metabase-lib/v1/Question";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";

import { useMcpVisualizationSelector } from "./useMcpVisualizationSelector";

jest.mock("metabase/viz-core", () => ({
  ...jest.requireActual("metabase/viz-core"),
  getSensibleVisualizations: jest.fn(),
}));

type View = "initial" | "preview" | "refresh";

it("keeps the default chart when an uncommitted query is abandoned", async () => {
  jest.mocked(getSensibleVisualizations).mockReturnValue({
    sensibleVisualizations: ["bar"],
    nonSensibleVisualizations: [],
  });
  const metadata = createMockMetadata();
  const blockedPreview = defer<void>();
  const queryInputs = {
    initial: {
      queryKey: "a",
      question: new Question(createMockCard({ display: "line" }), metadata),
      queryResults: [createMockDataset()],
    },
    preview: {
      queryKey: "b",
      question: new Question(createMockCard({ display: "scatter" }), metadata),
      queryResults: [createMockDataset()],
    },
    refresh: {
      queryKey: "a",
      question: new Question(createMockCard({ display: "bar" }), metadata),
      queryResults: [createMockDataset()],
    },
  } satisfies Record<
    View,
    Omit<Parameters<typeof useMcpVisualizationSelector>[0], "updateQuestion">
  >;

  function Preview(): never {
    throw blockedPreview.promise;
  }

  function ChartPicker({ view }: { view: View }) {
    const { sensibleChartTypes } = useMcpVisualizationSelector({
      ...queryInputs[view],
      updateQuestion: () => undefined,
    });
    return (
      <>
        {view === "preview" && <Preview />}
        <div>Default chart: {sensibleChartTypes[0]?.type}</div>
        {view === "refresh" && <div>Refreshed query</div>}
      </>
    );
  }

  function Harness() {
    const [view, setView] = useState<View>("initial");
    return (
      <>
        <button onClick={() => startTransition(() => setView("preview"))}>
          Preview new query
        </button>
        <button onClick={() => setView("refresh")}>
          Refresh current query
        </button>
        <Suspense fallback={<div>Loading preview</div>}>
          <ChartPicker view={view} />
        </Suspense>
      </>
    );
  }

  render(<Harness />);
  expect(screen.getByText("Default chart: line")).toBeVisible();
  await userEvent.click(
    screen.getByRole("button", { name: "Preview new query" }),
  );
  expect(screen.getByText("Default chart: line")).toBeVisible();
  await userEvent.click(
    screen.getByRole("button", { name: "Refresh current query" }),
  );
  expect(screen.getByText("Refreshed query")).toBeVisible();
  expect(screen.getByText("Default chart: line")).toBeVisible();
});
