import userEvent from "@testing-library/user-event";

import { screen } from "__support__/ui";

import { setup } from "./setup";

describe("InsightsAction (OSS)", () => {
  it("opens the usage analytics upsell for admins", async () => {
    await setup({ isUserAdmin: true });

    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.getByTestId("upsell-gem")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Insights" }));

    expect(
      await screen.findByText("See who’s doing what, when"),
    ).toBeInTheDocument();
  });

  it("sends the usage analytics campaign and the sidesheet location to the store", async () => {
    const mockWindowOpen = jest
      .spyOn(window, "open")
      .mockImplementation(() => null);
    await setup({ isForADashboard: true, isUserAdmin: true });

    await userEvent.click(screen.getByRole("button", { name: "Insights" }));
    await userEvent.click(
      await screen.findByRole("button", { name: "Try for free" }),
    );

    const url = new URL(String(mockWindowOpen.mock.lastCall?.[0]));
    mockWindowOpen.mockRestore();
    expect(url.searchParams.get("utm_campaign")).toBe("usage_analytics");
    expect(url.searchParams.get("utm_content")).toBe("dashboard-sidesheet");
  });

  it("renders nothing for non-admins", async () => {
    await setup({ isForADashboard: true, isUserAdmin: false });

    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });
});
