import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";

import { RefreshWidget } from "./RefreshWidget";

describe("RefreshWidget", () => {
  it("allows selecting a refresh period with the keyboard", async () => {
    const onRefreshPeriodChange = jest.fn<void, [number | null]>();
    renderWithProviders(
      <MockDashboardContext
        refreshPeriod={null}
        onRefreshPeriodChange={onRefreshPeriodChange}
      >
        <RefreshWidget />
      </MockDashboardContext>,
    );

    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Auto Refresh" })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    await userEvent.tab();
    expect(screen.getByText("Off")).toHaveFocus();
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "1 minute" })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onRefreshPeriodChange).toHaveBeenCalledWith(60);
    expect(
      screen.queryByRole("button", { name: "1 minute" }),
    ).not.toBeInTheDocument();
  });
});
