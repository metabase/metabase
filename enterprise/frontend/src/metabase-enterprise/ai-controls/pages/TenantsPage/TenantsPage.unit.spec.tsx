import userEvent from "@testing-library/user-event";

import { findRequests } from "__support__/server-mocks";
import { setupAIControlsTenantSettingsEndpoint } from "__support__/server-mocks/metabot";
import { setupPagedTenantsEndpoint } from "__support__/server-mocks/tenant";
import { mockSettings } from "__support__/settings";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import type { MetabotTenantSettings } from "metabase-types/api";
import {
  createMockMetabotTenantSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import { TenantsPage } from "./TenantsPage";

const PAGE_PATH = "/admin/metabot/tenants";

const TENANTS = Array.from({ length: 30 }, (_, index) =>
  createMockTenant({
    id: index + 1,
    name: `Tenant ${index + 1}`,
    slug: `tenant-${index + 1}`,
  }),
);

type SetupOpts = {
  initialRoute?: string;
  tenantSettings?: MetabotTenantSettings[] | number;
  hasTenantsFeature?: boolean;
  isUsingTenants?: boolean;
};

function setup({
  initialRoute = PAGE_PATH,
  tenantSettings = [],
  hasTenantsFeature = true,
  isUsingTenants = true,
}: SetupOpts = {}) {
  PLUGIN_TENANTS.isEnabled = hasTenantsFeature;
  setupPagedTenantsEndpoint(TENANTS);
  setupAIControlsTenantSettingsEndpoint(tenantSettings);

  const { router } = renderWithProviders(
    <Route path="/admin/metabot">
      <Route index element={<div>AI settings page</div>} />
      <Route path="tenants" element={<TenantsPage />} />
      <Route path="tenants/:tenantId" element={<div>Tenant page</div>} />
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

const findRow = (tenantName: string) =>
  screen.findByRole("row", { name: new RegExp(`^${tenantName}\\b`) });

describe("TenantsPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("lists the active tenants under its title", async () => {
    setup();

    expect(
      screen.getByRole("heading", { name: "Tenants", level: 1 }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "Open a tenant to change its models, prompt instructions and tools.",
      ),
    ).toBeInTheDocument();
    expect(await findRow("Tenant 1")).toBeInTheDocument();
    expect(
      screen.getAllByRole("columnheader").map(({ textContent }) => textContent),
    ).toEqual(["Tenant", "Own settings"]);

    const listRequests = (await findRequests("GET")).filter(({ url }) =>
      url.includes("/api/ee/tenant?"),
    );
    expect(listRequests).toHaveLength(1);
    expect(listRequests[0].url).toContain("status=active");
  });

  it.each([
    {
      settings: "all",
      values: {
        default_model: "eu/large",
        sql_system_prompt: "Be brief",
        disabled_tools: ["search"],
      },
      expected: "Models, System prompts, Tools",
    },
    {
      settings: "some",
      values: { mini_model: "eu/small", disabled_tools: ["search"] },
      expected: "Models, Tools",
    },
    { settings: "only empty", values: {}, expected: "None" },
  ])(
    "names the own settings of a tenant with $settings",
    async ({ values, expected }) => {
      setup({
        tenantSettings: [
          createMockMetabotTenantSettings({ tenant_id: 2, ...values }),
        ],
      });

      const row = await findRow("Tenant 2");
      expect(row).toHaveTextContent(new RegExp(`^Tenant 2${expected}$`));
      expect(await findRow("Tenant 1")).toHaveTextContent(/^Tenant 1None$/);
    },
  );

  it("pages and searches, and a new search goes back to the first page", async () => {
    const { getUrl } = setup();

    await findRow("Tenant 25");
    expect(screen.queryByText("Tenant 26")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Next page" }));
    expect(await findRow("Tenant 26")).toBeInTheDocument();
    expect(getUrl()).toBe(`${PAGE_PATH}?page=1`);

    const search = screen.getByPlaceholderText("Search tenants");
    await userEvent.type(search, "tenant ");
    await waitFor(() => expect(getUrl()).toBe(`${PAGE_PATH}?query=tenant`));
    // the trimmed URL must not remove the space that the admin just typed
    expect(search).toHaveValue("tenant ");

    await userEvent.type(search, "3");
    // the header, Tenant 3 and Tenant 30
    await waitFor(() => expect(screen.getAllByRole("row")).toHaveLength(3));
    expect(await findRow("Tenant 30")).toBeInTheDocument();
  });

  it("says when no tenant matches the search", async () => {
    setup({ initialRoute: `${PAGE_PATH}?query=initech` });

    expect(await screen.findByText("No tenants found")).toBeInTheDocument();
  });

  it("opens a tenant from a row of a list that was opened from its URL, and returns to it", async () => {
    const listUrl = `${PAGE_PATH}?page=1&query=tenant`;
    const { router, getUrl } = setup({ initialRoute: listUrl });

    const row = await findRow("Tenant 30");
    expect(screen.queryByText("Tenant 25")).not.toBeInTheDocument();
    await userEvent.click(row);

    expect(await screen.findByText("Tenant page")).toBeInTheDocument();
    expect(getUrl()).toBe(`${PAGE_PATH}/30?page=1&query=tenant`);

    act(() => router?.back());

    expect(await findRow("Tenant 30")).toBeInTheDocument();
    expect(screen.getByPlaceholderText("Search tenants")).toHaveValue("tenant");
    expect(getUrl()).toBe(listUrl);
  });

  it("shows an error and no tenants when the settings do not load", async () => {
    setup({ tenantSettings: 500 });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByText("Tenant 1")).not.toBeInTheDocument();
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
