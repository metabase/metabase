import { renderWithProviders, screen } from "__support__/ui";
import { PLUGIN_TRANSFORMS_PYTHON } from "metabase/plugins";
import { createMockTransform } from "metabase-types/api/mocks";

import { TransformTabs } from "./TransformTabs";

const transform = createMockTransform({ id: 12, name: "Daily revenue" });

function setup(initialRoute: string) {
  renderWithProviders(<TransformTabs transform={transform} />, {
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

describe("TransformTabs", () => {
  beforeAll(() => {
    PLUGIN_TRANSFORMS_PYTHON.shouldShowInspectTab = true;
  });

  afterAll(() => {
    PLUGIN_TRANSFORMS_PYTHON.shouldShowInspectTab = false;
  });

  it.each([
    "/data-studio/transforms/12-daily-revenue/inspect",
    "/data-studio/transforms/12/inspect",
    "/data-studio/transforms/12-stale-name/inspect",
    "/data-studio/transforms/12-stale-name/inspect/abc",
  ])("should select the Inspect tab at %s", (route) => {
    setup(route);
    expect(getSelectedTabs()).toEqual(["Inspect"]);
  });

  it("should not select the Inspect tab on another tab's page", () => {
    setup("/data-studio/transforms/12-stale-name/run");
    expect(getSelectedTabs()).toEqual(["Run"]);
  });

  it("should not select the Inspect tab on the page of another transform", () => {
    setup("/data-studio/transforms/120-x/inspect");
    expect(getSelectedTabs()).toEqual([]);
  });
});
