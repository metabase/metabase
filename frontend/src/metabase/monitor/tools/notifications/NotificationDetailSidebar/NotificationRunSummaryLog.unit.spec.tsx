import { renderWithProviders, screen } from "__support__/ui";
import type { NotificationRunSummary } from "metabase-types/api";

import { NotificationRunSummaryLog } from "./NotificationRunSummaryLog";

const setup = (runs: NotificationRunSummary[]) => {
  renderWithProviders(
    <NotificationRunSummaryLog
      title="Send history"
      runs={runs}
      isLoading={false}
      onViewAllClick={() => {}}
    />,
  );
};

describe("NotificationRunSummaryLog", () => {
  it("shows a Skipped badge for a tick skipped because there were no results", () => {
    setup([
      {
        at: "2026-12-04T10:00:00Z",
        error: "No results",
        status: "skipped",
      },
    ]);

    expect(screen.getByText("Skipped")).toBeInTheDocument();
  });

  it("keeps showing Successful and Failed badges for delivered and failed ticks", () => {
    setup([
      {
        at: "2026-12-04T10:00:00Z",
        error: null,
        status: "successful",
      },
      {
        at: "2026-12-04T09:00:00Z",
        error: "SMTP connection refused",
        status: "failing",
      },
    ]);

    expect(screen.getByText("Successful")).toBeInTheDocument();
    expect(screen.getByText("Failed")).toBeInTheDocument();
  });
});
