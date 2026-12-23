import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockCollection,
  createMockTransform,
} from "metabase-types/api/mocks";
import { createMockTransformTest } from "metabase-types/api/mocks/data-test";

import { TransformTestHeader } from "./TransformTestHeader";

const transform = createMockTransform({ id: 12, name: "Daily revenue" });
const test = createMockTransformTest({ id: 5, transform_id: 12 });

function setup(initialRoute: string) {
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root", name: "Our analytics" })],
  });
  renderWithProviders(
    <TransformTestHeader transform={transform} test={test} />,
    { withRouter: true, initialRoute },
  );
}

function getSelectedTabs() {
  return screen
    .getAllByRole("tab")
    .filter((tab) => tab.getAttribute("aria-selected") === "true")
    .map((tab) => tab.getAttribute("aria-label"));
}

describe("TransformTestHeader", () => {
  it.each([
    "/data-studio/transforms/12-daily-revenue/tests/5/runs",
    "/data-studio/transforms/12/tests/5/runs",
    "/data-studio/transforms/12-stale-name/tests/5/runs",
  ])("should select the Runs tab at %s", (route) => {
    setup(route);
    expect(getSelectedTabs()).toEqual(["Runs"]);
  });

  it("should select the Overview tab, not Runs, on the test page", () => {
    setup("/data-studio/transforms/12-stale-name/tests/5");
    expect(getSelectedTabs()).toEqual(["Overview"]);
  });
});
