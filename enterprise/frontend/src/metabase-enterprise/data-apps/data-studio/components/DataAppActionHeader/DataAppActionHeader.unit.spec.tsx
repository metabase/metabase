import { renderWithProviders, screen } from "__support__/ui";
import { createMockQueryAction } from "metabase-types/api/mocks";
import { createMockDataApp } from "metabase-types/api/mocks/data-app";

import { DataAppActionHeader } from "./DataAppActionHeader";

const app = createMockDataApp({ slug: "2024-sales" });
const action = createMockQueryAction({ id: 4, name: "Update order" });
const BASE = "/data-studio/apps/2024-sales/actions";

function setup(initialRoute: string) {
  renderWithProviders(<DataAppActionHeader app={app} action={action} />, {
    withRouter: true,
    initialRoute,
  });
}

function getSelectedTabs() {
  return screen
    .getAllByRole("tab")
    .filter((tab) => tab.getAttribute("aria-selected") === "true")
    .map((tab) => tab.getAttribute("aria-label"));
}

describe("DataAppActionHeader", () => {
  it.each([
    `${BASE}/4-update-order/fields`,
    `${BASE}/4/fields`,
    `${BASE}/4-stale-name/fields/abc`,
  ])("should select the Fields tab at %s", (route) => {
    setup(route);
    expect(getSelectedTabs()).toEqual(["Fields"]);
  });

  it("should select the Definition tab, not Fields, on the action page", () => {
    setup(`${BASE}/4-stale-name`);
    expect(getSelectedTabs()).toEqual(["Definition"]);
  });

  it("should not select the Fields tab on the page of another action", () => {
    setup(`${BASE}/40/fields`);
    expect(getSelectedTabs()).toEqual([]);
  });
});
