import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { createMockUser } from "metabase-types/api/mocks";

import { TransformTableRemappingListPage } from "./TransformTableRemappingListPage";

type SetupOpts = {
  isAdmin?: boolean;
};

function setup({ isAdmin = true }: SetupOpts = {}) {
  renderWithProviders(
    <Route
      path={Urls.transformTableRemappingList()}
      element={<TransformTableRemappingListPage />}
    />,
    {
      withRouter: true,
      initialRoute: Urls.transformTableRemappingList(),
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );
}

describe("TransformTableRemappingListPage", () => {
  it("shows an empty state without remappings", async () => {
    setup();

    expect(
      await screen.findByText("No table remappings yet"),
    ).toBeInTheDocument();
  });

  it("is not found for a user who is not an admin", async () => {
    setup({ isAdmin: false });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
  });
});
