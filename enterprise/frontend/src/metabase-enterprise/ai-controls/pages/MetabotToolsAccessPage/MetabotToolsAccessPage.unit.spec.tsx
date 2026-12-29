import userEvent from "@testing-library/user-event";

import { findRequests } from "__support__/server-mocks";
import {
  setupAIControlsTenantSettingsEndpoint,
  setupAIControlsTenantToolsEndpoint,
} from "__support__/server-mocks/metabot";
import {
  setupMissingTenantEndpoint,
  setupPagedTenantsEndpoint,
} from "__support__/server-mocks/tenant";
import { mockSettings } from "__support__/settings";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import {
  createMockMetabotTenantSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import { MetabotToolsAccessPage } from "./MetabotToolsAccessPage";
import { DESIGNS } from "./designs";
import type { DesignProps } from "./designs/types";

const PAGE_PATH = "/admin/metabot/usage-controls/metabot-tools-access";
const MISSING_TENANT_ID = 99;

const TENANTS = Array.from({ length: 30 }, (_, index) =>
  createMockTenant({
    id: index + 1,
    name: `Tenant ${index + 1}`,
    slug: `tenant-${index + 1}`,
  }),
);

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
  setupMissingTenantEndpoint(MISSING_TENANT_ID);
  setupPagedTenantsEndpoint(TENANTS);
  setupAIControlsTenantToolsEndpoint([
    { name: "run_query", description: "Run a query and read its rows." },
    { name: "search", description: "Search for content." },
  ]);
  setupAIControlsTenantSettingsEndpoint([
    createMockMetabotTenantSettings({
      tenant_id: 1,
      disabled_tools: ["run_query", "search"],
    }),
    createMockMetabotTenantSettings({
      tenant_id: 2,
      default_model: "eu/large",
    }),
    createMockMetabotTenantSettings({
      tenant_id: 30,
      disabled_tools: ["search"],
    }),
  ]);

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
const findRow = (tenantName: string) =>
  screen.findByRole("row", { name: new RegExp(`^${tenantName}\\b`) });
const findTenantHeading = (name: string) =>
  screen.findByRole("heading", { name, level: 2 });

describe("MetabotToolsAccessPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("opens on Specific tenants", async () => {
    const { getUrl } = setup();

    expect(
      screen.getByRole("heading", { name: "Metabot tools access", level: 1 }),
    ).toBeInTheDocument();
    expect(
      screen.getAllByRole("tab").map(({ textContent }) => textContent),
    ).toEqual(["User groups", "Tenant groups", "Specific tenants"]);
    expect(
      screen.getByRole("tab", { name: "Specific tenants" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(await findRow("Tenant 1")).toBeInTheDocument();
    expect(getUrl()).toBe(PAGE_PATH);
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
    const { getUrl } = setup();

    await openTab(tab);

    const panel = within(screen.getByRole("tabpanel", { name: tab }));
    expect(panel.getByText(message)).toBeInTheDocument();
    expect(panel.queryByRole("checkbox")).not.toBeInTheDocument();
    expect(panel.queryByRole("button")).not.toBeInTheDocument();
    expect(getUrl()).toBe(
      `${PAGE_PATH}?tab=${tab.toLowerCase().replace(" ", "-")}`,
    );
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

  describe("list of tenants", () => {
    it("shows the disabled tools of each tenant", async () => {
      setup();

      expect(await findRow("Tenant 1")).toHaveTextContent("run_query, search");
      expect(await findRow("Tenant 2")).toHaveTextContent("None");
      expect(await findRow("Tenant 3")).toHaveTextContent("None");
      expect(
        screen
          .getAllByRole("columnheader")
          .map(({ textContent }) => textContent),
      ).toEqual(["Tenant", "Disabled tools"]);
    });

    it("pages and searches, and a new search goes back to the first page", async () => {
      const { getUrl } = setup();

      await findRow("Tenant 25");
      await userEvent.click(screen.getByRole("button", { name: "Next page" }));
      expect(await findRow("Tenant 30")).toBeInTheDocument();
      expect(getUrl()).toBe(`${PAGE_PATH}?page=1`);

      await userEvent.type(
        screen.getByPlaceholderText("Search tenants"),
        "tenant 3",
      );

      // the header, Tenant 3 and Tenant 30
      await waitFor(() => expect(screen.getAllByRole("row")).toHaveLength(3));
      await waitFor(() => expect(getUrl()).toBe(`${PAGE_PATH}?query=tenant+3`));
    });

    it("opens the tools of a tenant from its row, and leads back to the same search and page", async () => {
      const listUrl = `${PAGE_PATH}?page=1&query=tenant`;
      const { getUrl } = setup({ initialRoute: listUrl });

      await userEvent.click(await findRow("Tenant 30"));

      expect(await findTenantHeading("Tenant 30")).toBeInTheDocument();
      expect(
        await screen.findByRole("checkbox", {
          name: "Allow search for Tenant 30",
        }),
      ).not.toBeChecked();
      expect(
        screen.getByRole("checkbox", { name: "Allow run_query for Tenant 30" }),
      ).toBeChecked();
      expect(getUrl()).toBe(`${PAGE_PATH}?page=1&query=tenant&tenant=30`);

      await userEvent.click(
        screen.getByRole("button", { name: /Specific tenants/ }),
      );

      expect(await findRow("Tenant 30")).toBeInTheDocument();
      expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
      expect(screen.getByPlaceholderText("Search tenants")).toHaveValue(
        "tenant",
      );
      expect(getUrl()).toBe(listUrl);
    });

    it("returns to the list with the browser's back button", async () => {
      const { router, getUrl } = setup();
      await userEvent.click(await findRow("Tenant 2"));
      await findTenantHeading("Tenant 2");

      act(() => router?.back());

      expect(await findRow("Tenant 2")).toBeInTheDocument();
      expect(getUrl()).toBe(PAGE_PATH);
    });

    it("opens a tenant from the URL", async () => {
      setup({ initialRoute: `${PAGE_PATH}?tenant=1` });

      expect(await findTenantHeading("Tenant 1")).toBeInTheDocument();
      expect(
        await screen.findByRole("checkbox", {
          name: "Allow run_query for Tenant 1",
        }),
      ).not.toBeChecked();
    });

    it("shows the error of the request for a tenant that does not exist", async () => {
      setup({ initialRoute: `${PAGE_PATH}?tenant=${MISSING_TENANT_ID}` });

      expect(await screen.findByText("Not found.")).toBeInTheDocument();
      expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: /Specific tenants/ }),
      ).toBeInTheDocument();
    });
  });

  describe("?design=", () => {
    function OtherDesign({ urlState, patchUrlState }: DesignProps) {
      return (
        <button
          onClick={() => patchUrlState({ tenant: 2 }, { immediate: true })}
        >
          Other layout, tenant {urlState.tenant ?? "none"}
        </button>
      );
    }

    beforeEach(() => {
      DESIGNS.other = OtherDesign;
    });

    afterEach(() => {
      delete DESIGNS.other;
    });

    it("shows the layout with that key, and stays in the URL", async () => {
      const { getUrl } = setup({ initialRoute: `${PAGE_PATH}?design=other` });

      await userEvent.click(
        await screen.findByRole("button", {
          name: "Other layout, tenant none",
        }),
      );

      expect(
        await screen.findByRole("button", { name: "Other layout, tenant 2" }),
      ).toBeInTheDocument();
      expect(getUrl()).toBe(`${PAGE_PATH}?design=other&tenant=2`);
      // the page itself loads nothing for a layout
      expect(await findRequests("GET")).toEqual([]);
    });

    it.each(["", "?design=list", "?design=unknown", "?design=constructor"])(
      "shows the list of tenants for '%s'",
      async (search) => {
        setup({ initialRoute: `${PAGE_PATH}${search}` });

        expect(await findRow("Tenant 1")).toBeInTheDocument();
        expect(screen.queryByText(/Other layout/)).not.toBeInTheDocument();
      },
    );
  });
});
