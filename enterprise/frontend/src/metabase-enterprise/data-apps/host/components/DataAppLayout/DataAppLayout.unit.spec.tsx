import { setupDataAppEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import type { DataApp } from "metabase-types/api";
import { createMockDataApp } from "metabase-types/api/mocks";

import { DataAppLayout } from "./DataAppLayout";

interface SetupOpts {
  app?: DataApp;
}

function setup({ app = createMockDataApp({ slug: "sales" }) }: SetupOpts = {}) {
  setupDataAppEndpoint(app);

  renderWithProviders(
    <Route
      path=":slug"
      element={
        <DataAppLayout>
          <div>app content</div>
        </DataAppLayout>
      }
    />,
    { withRouter: true, initialRoute: `/${app.slug}` },
  );
}

describe("DataAppLayout", () => {
  it("renders the data-app content", () => {
    setup();

    expect(screen.getByText("app content")).toBeInTheDocument();
  });

  it("sets browser tab title to app name", async () => {
    setup({ app: createMockDataApp({ slug: "sales", name: "Sales" }) });

    await waitFor(() => expect(document.title).toContain("Sales"));
  });
});
