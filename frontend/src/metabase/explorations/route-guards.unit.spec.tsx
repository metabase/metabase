import { setupUserMetabotPermissionsEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type { UserMetabotPermissions } from "metabase-types/api";
import { createMockUserMetabotPermissions } from "metabase-types/api/mocks";

import { CanCreateExploration } from "./route-guards";

interface SetupOpts {
  isMetabotEnabled?: boolean;
  nlqPermission?: UserMetabotPermissions["metabot-nlq"];
}

const setup = ({
  isMetabotEnabled = true,
  nlqPermission = "yes",
}: SetupOpts = {}) => {
  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions({ "metabot-nlq": nlqPermission }),
  );

  renderWithProviders(
    <>
      <Route path="/question/research" element={<CanCreateExploration />}>
        <Route index element={<div data-testid="new-research-page" />} />
      </Route>
      <Route
        path="/unauthorized"
        element={<div data-testid="unauthorized-page" />}
      />
    </>,
    {
      withRouter: true,
      initialRoute: "/question/research",
      storeInitialState: createMockState({
        settings: mockSettings({
          "metabot-enabled?": isMetabotEnabled,
          "llm-metabot-configured?": true,
        }),
      }),
    },
  );
};

describe("CanCreateExploration", () => {
  it("renders the new research page with Chat and NLQ access", async () => {
    setup();

    expect(await screen.findByTestId("new-research-page")).toBeInTheDocument();
    expect(screen.queryByTestId("unauthorized-page")).not.toBeInTheDocument();
  });

  it("redirects without Chat and NLQ access", async () => {
    setup({ nlqPermission: "no" });

    expect(await screen.findByTestId("unauthorized-page")).toBeInTheDocument();
    expect(screen.queryByTestId("new-research-page")).not.toBeInTheDocument();
  });

  it("redirects when Metabot or AI features are off", async () => {
    setup({ isMetabotEnabled: false });

    expect(await screen.findByTestId("unauthorized-page")).toBeInTheDocument();
    expect(screen.queryByTestId("new-research-page")).not.toBeInTheDocument();
  });
});
