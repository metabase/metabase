import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";

import { HttpActionsSectionHeader } from "./HttpActionsSectionHeader";

describe("HttpActionsSectionHeader", () => {
  it.each([
    { route: "/data-studio/http-actions/", tab: "Actions" },
    { route: "/data-studio/http-actions/secrets/", tab: "Secrets" },
    { route: "/data-studio/http-actions/variables/", tab: "Variables" },
  ])("selects the $tab tab at $route", ({ route, tab }) => {
    renderWithProviders(
      <Route path="*" element={<HttpActionsSectionHeader />} />,
      { withRouter: true, initialRoute: route },
    );

    expect(
      screen
        .getAllByRole("tab", { selected: true })
        .map((selected) => selected.getAttribute("aria-label")),
    ).toEqual([tab]);
  });
});
