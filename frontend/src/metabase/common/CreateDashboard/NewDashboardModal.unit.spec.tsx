import userEvent from "@testing-library/user-event";

import {
  setupDashboardCreationEndpoints,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import { createMockDashboard, createMockUser } from "metabase-types/api/mocks";

import { NewDashboardModal } from "./NewDashboardModal";

function setup() {
  setupDashboardCreationEndpoints({
    dashboard: createMockDashboard({ id: 42, name: "Sales" }),
  });
  setupDatabasesEndpoints([]);
  const onClose = jest.fn<void, []>();
  const { router, store } = renderWithProviders(
    <>
      <Route path="/" element={<NewDashboardModal onClose={onClose} />} />
      <Route path="/dashboard/:slug" element={<div>Dashboard editor</div>} />
    </>,
    {
      withRouter: true,
      storeInitialState: createMockState({ currentUser: createMockUser() }),
    },
  );
  return { router, store, onClose };
}

describe("NewDashboardModal", () => {
  it("opens the created dashboard in edit mode and closes the navbar", async () => {
    const { router, store, onClose } = setup();
    await userEvent.type(await screen.findByLabelText("Name"), "Sales");
    await userEvent.click(screen.getByRole("button", { name: "Create" }));
    expect(await screen.findByText("Dashboard editor")).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/dashboard/42-sales");
    expect(router?.location.hash).toBe("#edit");
    expect(store.getState().app.isNavbarOpen).toBe(false);
    expect(onClose).toHaveBeenCalled();
  });

  it("closes without navigating when canceled", async () => {
    const { router, onClose } = setup();
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(router?.location.pathname).toBe("/");
  });
});
