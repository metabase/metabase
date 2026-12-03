import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import { render, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockDataset,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { useAdhocBreakoutQuery } from "./useAdhocBreakoutQuery";
import { useHasData } from "./useHasData";

jest.mock("./useAdhocBreakoutQuery");

const PENDING_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
const READY_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
const COUNT = createMockDataset({
  data: createMockDatasetData({ rows: [[1]] }),
});

function CountStatus({ suspend }: { suspend: () => never }) {
  const [phase, setPhase] = useState<"initial" | "ready" | "waiting">(
    "initial",
  );
  const { isInitialLoading } = useHasData(
    phase === "ready" ? READY_QUERY : PENDING_QUERY,
  );
  if (phase === "ready") {
    suspend();
  }
  return (
    <>
      <button onClick={() => startTransition(() => setPhase("ready"))}>
        Show count
      </button>
      <button onClick={() => setPhase("waiting")}>Keep waiting</button>
      <p>{isInitialLoading ? "Loading first count" : "Count has loaded"}</p>
    </>
  );
}

it("does not treat an uncommitted count as the first loaded result", async () => {
  jest.mocked(useAdhocBreakoutQuery).mockImplementation((query) => {
    const data = query === READY_QUERY ? COUNT : undefined;
    return {
      data,
      currentData: data,
      isFetching: !data,
      jsQuery: null,
      error: null,
    };
  });
  const { promise } = defer<void>();
  const suspend = jest.fn(() => {
    throw promise;
  });
  render(
    <Suspense fallback="Loading route">
      <CountStatus suspend={suspend} />
    </Suspense>,
  );
  expect(screen.getByText("Loading first count")).toBeInTheDocument();

  await userEvent.click(screen.getByRole("button", { name: "Show count" }));
  expect(suspend).toHaveBeenCalled();
  await userEvent.click(screen.getByRole("button", { name: "Keep waiting" }));

  expect(screen.getByText("Loading first count")).toBeInTheDocument();
});
