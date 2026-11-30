import { setupDataAppEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import { createMockDataApp } from "metabase-types/api/mocks";

import { DataAppLayout } from "./DataAppLayout";

function setup() {
  const app = createMockDataApp({ slug: "sales", name: "Sales" });
  setupDataAppEndpoint(app);

  renderWithProviders(
    <Route path=":slug" element={<DataAppLayout />}>
      <Route path="questions" element={<div>questions page</div>} />
    </Route>,
    { withRouter: true, initialRoute: `/${app.slug}/questions` },
  );
}

describe("DataAppLayout", () => {
  it("sets browser tab title to app name on nested page", async () => {
    setup();

    expect(await screen.findByText("questions page")).toBeInTheDocument();
    await waitFor(() => expect(document.title).toContain("Sales"));
  });
});
