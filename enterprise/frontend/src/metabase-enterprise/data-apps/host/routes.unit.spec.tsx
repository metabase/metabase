import { createMockSettingsState, createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { IsAdmin } from "metabase/route-guards";
import { Route } from "metabase/router";
import { createMockUser } from "metabase-types/api/mocks";

import { getRoutes } from "./routes";

type SetupOpts = {
  isAdmin: boolean;
};

function setup({ isAdmin }: SetupOpts) {
  return renderWithProviders(
    <>
      {getRoutes(IsAdmin)}
      <Route path="/unauthorized" element={<div>Unauthorized</div>} />
    </>,
    {
      withRouter: true,
      initialRoute: "/data-apps",
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: createMockSettingsState({ "has-user-setup": true }),
      }),
    },
  );
}

describe("data app host routes", () => {
  it("shows the guide to an admin", async () => {
    setup({ isAdmin: true });

    expect(
      await screen.findByRole("heading", { name: "How to build a data app" }),
    ).toBeInTheDocument();
  });

  it("sends a non-admin who opens the guide to the unauthorized page", async () => {
    const { router } = setup({ isAdmin: false });

    await waitFor(() => {
      expect(router?.location.pathname).toBe("/unauthorized");
    });
    expect(
      screen.queryByRole("heading", { name: "How to build a data app" }),
    ).not.toBeInTheDocument();
  });
});
