import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import { setupApiKeyEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { useListApiKeysQuery } from "metabase/admin/settings/api/api-key";
import { defer } from "metabase/utils/promise";

import { useApiKeyUsageHasData } from "./useApiKeyUsageHasData";

function UsageStatus({ suspend }: { suspend: () => never }) {
  const [phase, setPhase] = useState<"initial" | "ready" | "waiting">(
    "initial",
  );
  const { data: keys } = useListApiKeysQuery();
  const { isInitialLoading } = useApiKeyUsageHasData({
    provider: null,
    table: null,
    groupMembersTable: null,
    isLoadingTables: phase !== "ready",
    dateFilter: { type: "relative", unit: "day", value: -7 },
  });
  if (phase === "ready") {
    suspend();
  }
  return (
    <>
      {keys && (
        <button onClick={() => startTransition(() => setPhase("ready"))}>
          Show usage
        </button>
      )}
      <button onClick={() => setPhase("waiting")}>Keep waiting</button>
      <p>
        {isInitialLoading
          ? "Loading API key usage"
          : "API key usage has loaded"}
      </p>
    </>
  );
}

it("does not treat uncommitted readiness as the first loaded result", async () => {
  setupApiKeyEndpoints([]);
  const { promise } = defer<void>();
  const suspend = jest.fn(() => {
    throw promise;
  });
  renderWithProviders(
    <Suspense fallback="Loading route">
      <UsageStatus suspend={suspend} />
    </Suspense>,
  );
  expect(screen.getByText("Loading API key usage")).toBeInTheDocument();

  await userEvent.click(
    await screen.findByRole("button", { name: "Show usage" }),
  );
  expect(suspend).toHaveBeenCalled();
  await userEvent.click(screen.getByRole("button", { name: "Keep waiting" }));

  expect(screen.getByText("Loading API key usage")).toBeInTheDocument();
});
