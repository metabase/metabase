import userEvent from "@testing-library/user-event";

import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, within } from "__support__/ui";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";

import { MetabotToolsAccessPage } from "./MetabotToolsAccessPage";

const PAGE_PATH = "/admin/metabot/usage-controls/metabot-tools-access";

type SetupOpts = {
  initialRoute?: string;
  hasTenantsFeature?: boolean;
  isUsingTenants?: boolean;
};

function setup({
  initialRoute = PAGE_PATH,
  hasTenantsFeature = true,
  isUsingTenants = true,
}: SetupOpts = {}) {
  PLUGIN_TENANTS.isEnabled = hasTenantsFeature;

  const { router } = renderWithProviders(
    <Route path="/admin/metabot">
      <Route index element={<div>AI settings page</div>} />
      <Route
        path="usage-controls/metabot-tools-access"
        element={<MetabotToolsAccessPage />}
      />
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: {
        settings: mockSettings({ "use-tenants": isUsingTenants }),
      },
    },
  );
  const getUrl = () => `${router?.location.pathname}${router?.location.search}`;
  return { router, getUrl };
}

const openTab = (name: string) =>
  userEvent.click(screen.getByRole("tab", { name }));

describe("MetabotToolsAccessPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("opens on Specific tenants", () => {
    setup();

    expect(
      screen.getByRole("heading", { name: "Metabot tools access", level: 1 }),
    ).toBeInTheDocument();
    expect(
      screen.getAllByRole("tab").map(({ textContent }) => textContent),
    ).toEqual(["User groups", "Tenant groups", "Specific tenants"]);
    expect(
      screen.getByRole("tab", { name: "Specific tenants" }),
    ).toHaveAttribute("aria-selected", "true");
  });

  it.each([
    {
      tab: "User groups",
      message:
        "Tool access by user group is not available yet. Nothing here limits Metabot's tools.",
    },
    {
      tab: "Tenant groups",
      message:
        "Tool access by tenant group is not available yet. Nothing here limits Metabot's tools.",
    },
  ])("shows only a message in $tab", async ({ tab, message }) => {
    setup();

    await openTab(tab);

    const panel = within(screen.getByRole("tabpanel", { name: tab }));
    expect(panel.getByText(message)).toBeInTheDocument();
    expect(panel.queryByRole("checkbox")).not.toBeInTheDocument();
    expect(panel.queryByRole("button")).not.toBeInTheDocument();
  });

  it.each([
    {
      condition: "the tenants feature is missing",
      opts: { hasTenantsFeature: false },
    },
    { condition: "tenants are off", opts: { isUsingTenants: false } },
  ])("leads to the AI settings when $condition", async ({ opts }) => {
    const { getUrl } = setup(opts);

    expect(await screen.findByText("AI settings page")).toBeInTheDocument();
    expect(getUrl()).toBe("/admin/metabot");
  });
});
