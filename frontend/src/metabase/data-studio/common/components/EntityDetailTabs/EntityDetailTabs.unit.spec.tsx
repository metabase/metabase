import { renderWithProviders, screen } from "__support__/ui";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";

import { EntityDetailTabs } from "./EntityDetailTabs";

const BASE = "/data-studio/data/database/1/schema/1:PUBLIC/table/5/segments";
const URLS = {
  definition: `${BASE}/3-active-users`,
  revisions: `${BASE}/3-active-users/revisions`,
  dependencies: `${BASE}/3-active-users/dependencies`,
};

function setup(initialRoute: string) {
  renderWithProviders(<EntityDetailTabs urls={URLS} />, {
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

describe("EntityDetailTabs", () => {
  beforeAll(() => {
    PLUGIN_DEPENDENCIES.isEnabled = true;
  });

  afterAll(() => {
    PLUGIN_DEPENDENCIES.isEnabled = false;
  });

  it.each([
    `${BASE}/3-active-users/revisions`,
    `${BASE}/3/revisions`,
    `${BASE}/3-stale-name/revisions`,
  ])("should select the Revision history tab at %s", (route) => {
    setup(route);
    expect(getSelectedTabs()).toEqual(["Revision history"]);
  });

  it.each([
    `${BASE}/3-active-users/dependencies`,
    `${BASE}/3/dependencies`,
    `${BASE}/3-stale-name/dependencies`,
  ])("should select the Dependencies tab at %s", (route) => {
    setup(route);
    expect(getSelectedTabs()).toEqual(["Dependencies"]);
  });

  it("should select no other tab than the one of the current page", () => {
    setup(`${BASE}/3/revisions`);
    expect(getSelectedTabs()).not.toContain("Dependencies");
    expect(getSelectedTabs()).not.toContain("Definition");
  });

  it("should not select a tab of another entity with the same id prefix", () => {
    setup(`${BASE}/30/revisions`);
    expect(getSelectedTabs()).toEqual([]);
  });
});
