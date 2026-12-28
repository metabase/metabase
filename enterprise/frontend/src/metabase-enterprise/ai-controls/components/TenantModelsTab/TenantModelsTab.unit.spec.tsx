import userEvent from "@testing-library/user-event";
import fetchMock, { type RouteResponse } from "fetch-mock";

import { findRequests } from "__support__/server-mocks";
import {
  setupAIControlsTenantSettingsEndpoint,
  setupLlmModelsEndpoint,
  setupUpdateAIControlsTenantSettingsEndpoint,
} from "__support__/server-mocks/metabot";
import { setupTenantEntpoints } from "__support__/server-mocks/tenant";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { defer } from "metabase/utils/promise";
import type { MetabotTenantSettings, Tenant } from "metabase-types/api";
import {
  createMockLlmConnectionModels,
  createMockLlmModel,
  createMockMetabotTenantSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import { TenantModelsTab } from "./TenantModelsTab";

const CONNECTION_MODELS = [
  createMockLlmConnectionModels({
    key: "main",
    name: "Main",
    models: [
      createMockLlmModel({ id: "opus", display_name: "Opus" }),
      createMockLlmModel({ id: "haiku", display_name: "Haiku" }),
    ],
  }),
  createMockLlmConnectionModels({
    key: "eu",
    name: "EU",
    models: [createMockLlmModel({ id: "vendor/large", display_name: "Large" })],
  }),
];

const ACME = createMockTenant({ id: 1, name: "Acme", slug: "acme" });
const GLOBEX = createMockTenant({ id: 2, name: "Globex", slug: "globex" });

type SetupOpts = {
  tenants?: Tenant[];
  tenantSettings?: MetabotTenantSettings[];
  updateResponse?: RouteResponse;
};

/** Answer the tenant list the way the server does, with a search and pages. */
function setupPagedTenantsEndpoint(tenants: Tenant[]) {
  setupTenantEntpoints(tenants);
  fetchMock.modifyRoute("tenants", {
    response: ({ url }) => {
      const { searchParams } = new URL(url, "http://localhost");
      const query = searchParams.get("query") ?? "";
      const limit = Number(searchParams.get("limit"));
      const offset = Number(searchParams.get("offset"));
      const matches = tenants.filter((tenant) =>
        tenant.name.toLowerCase().includes(query.toLowerCase()),
      );
      return {
        data: matches.slice(offset, offset + limit),
        total: matches.length,
        limit,
        offset,
      };
    },
  });
}

async function setup({
  tenants = [ACME, GLOBEX],
  tenantSettings = [],
  updateResponse = 500,
}: SetupOpts = {}) {
  setupPagedTenantsEndpoint(tenants);
  setupAIControlsTenantSettingsEndpoint(tenantSettings);
  setupUpdateAIControlsTenantSettingsEndpoint(updateResponse);
  setupLlmModelsEndpoint(CONNECTION_MODELS);

  renderWithProviders(
    <>
      <TenantModelsTab />
      <UndoListing />
    </>,
    {
      storeInitialState: {
        settings: mockSettings({
          "llm-metabot-provider": "main/opus",
          "llm-mini-model": "main/haiku",
        }),
      },
    },
  );

  await waitFor(() =>
    expect(getCell(`Default model for ${tenants[0].name}`)).toBeEnabled(),
  );
}

const getCell = (label: string) =>
  screen.getByRole("combobox", { name: label });

async function pickModel(label: string, model: string) {
  await userEvent.click(getCell(label));
  const listbox = await screen.findByRole("listbox");
  await userEvent.click(within(listbox).getByRole("option", { name: model }));
}

describe("TenantModelsTab", () => {
  it("shows the models of each active tenant", async () => {
    await setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          default_model: "eu/vendor/large",
          mini_model: "main/haiku",
        }),
      ],
    });

    expect(screen.getAllByRole("row")).toHaveLength(3);
    expect(screen.getByText("Acme")).toBeInTheDocument();
    expect(screen.getByText("Globex")).toBeInTheDocument();
    expect(getCell("Default model for Acme")).toHaveValue("EU · Large");
    expect(getCell("Mini model for Acme")).toHaveValue("Main · Haiku");
    expect(getCell("Default model for Globex")).toHaveValue("");
    expect(getCell("Mini model for Globex")).toHaveValue("");

    const [tenantsRequest] = (await findRequests("GET")).filter(({ url }) =>
      url.includes("/api/ee/tenant"),
    );
    expect(tenantsRequest.url).toContain("status=active");
  });

  it("says which model an empty cell uses", async () => {
    await setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          default_model: "eu/vendor/large",
        }),
      ],
    });

    expect(getCell("Mini model for Acme")).toHaveAttribute(
      "placeholder",
      "Automatic, same provider",
    );
    expect(getCell("Default model for Globex")).toHaveAttribute(
      "placeholder",
      "Internal: Opus",
    );
    expect(getCell("Mini model for Globex")).toHaveAttribute(
      "placeholder",
      "Internal: Haiku",
    );
  });

  it("pages through the tenants, and a new search starts at the first page", async () => {
    const tenants = Array.from({ length: 30 }, (_, index) =>
      createMockTenant({
        id: index + 1,
        name: `Tenant ${index + 1}`,
        slug: `tenant-${index + 1}`,
      }),
    );
    await setup({ tenants });

    expect(screen.getByText("Tenant 25")).toBeInTheDocument();
    expect(screen.queryByText("Tenant 26")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Next page" }));

    expect(await screen.findByText("Tenant 26")).toBeInTheDocument();
    expect(screen.queryByText("Tenant 25")).not.toBeInTheDocument();

    await userEvent.type(
      screen.getByPlaceholderText("Search tenants"),
      "tenant 3",
    );

    // on the second page this search would show nothing
    await waitFor(() => expect(screen.getAllByRole("row")).toHaveLength(3));
    expect(screen.getByText("Tenant 3")).toBeInTheDocument();
    expect(screen.getByText("Tenant 30")).toBeInTheDocument();
  });

  it("says when no tenant matches the search", async () => {
    await setup();

    await userEvent.type(
      screen.getByPlaceholderText("Search tenants"),
      "Initech",
    );

    expect(await screen.findByText("No tenants found")).toBeInTheDocument();
  });

  it("saves a picked model at once, and only that model", async () => {
    const saved = createMockMetabotTenantSettings({
      tenant_id: ACME.id,
      default_model: "eu/vendor/large",
    });
    const { promise, resolve } = defer<MetabotTenantSettings>();
    await setup({ updateResponse: promise });

    await pickModel("Default model for Acme", "Large");

    await waitFor(() =>
      expect(getCell("Default model for Acme")).toBeDisabled(),
    );
    expect(getCell("Default model for Acme")).toHaveValue("EU · Large");
    expect(getCell("Mini model for Acme")).toBeEnabled();

    setupAIControlsTenantSettingsEndpoint([saved]);
    resolve(saved);

    await waitFor(() =>
      expect(getCell("Default model for Acme")).toBeEnabled(),
    );
    expect(getCell("Default model for Acme")).toHaveValue("EU · Large");
    expect(getCell("Mini model for Acme")).toHaveAttribute(
      "placeholder",
      "Automatic, same provider",
    );

    const requests = await findRequests("PUT");
    expect(requests).toHaveLength(1);
    expect(requests[0].url).toMatch(
      /\/api\/ee\/ai-controls\/tenant-settings\/1$/,
    );
    expect(requests[0].body).toEqual({ default_model: "eu/vendor/large" });
  });

  it("sends null when a model is cleared", async () => {
    const cleared = createMockMetabotTenantSettings({
      tenant_id: ACME.id,
      default_model: "eu/vendor/large",
    });
    await setup({
      tenantSettings: [{ ...cleared, mini_model: "main/haiku" }],
      updateResponse: cleared,
    });
    setupAIControlsTenantSettingsEndpoint([cleared]);

    const cells = within(
      screen.getByRole("row", { name: /Acme/ }),
    ).getAllByRole("cell");
    await userEvent.click(
      within(cells[2]).getByRole("button", { hidden: true }),
    );

    await waitFor(() => expect(getCell("Mini model for Acme")).toHaveValue(""));
    const requests = await findRequests("PUT");
    expect(requests.map(({ body }) => body)).toEqual([{ mini_model: null }]);
  });

  it("shows the server's message and the old model when a save fails", async () => {
    await setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          default_model: "main/opus",
        }),
      ],
      updateResponse: { status: 400, body: { message: "Unsupported model" } },
    });

    await pickModel("Default model for Acme", "Large");

    expect(await screen.findByText("Unsupported model")).toBeInTheDocument();
    expect(getCell("Default model for Acme")).toHaveValue("Main · Opus");
    expect(getCell("Default model for Acme")).toBeEnabled();
  });

  it("shows the reference and an error when the connection is gone", async () => {
    await setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          default_model: "gone/large",
        }),
      ],
    });

    expect(getCell("Default model for Acme")).toHaveValue("gone/large");
    expect(
      screen.getAllByText("This model's connection no longer exists"),
    ).toHaveLength(1);
  });

  it("shows no error for an unlisted model of a connection that exists", async () => {
    await setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          default_model: "eu/retired",
        }),
      ],
    });

    expect(getCell("Default model for Acme")).toHaveValue("eu/retired");
    expect(
      screen.queryByText("This model's connection no longer exists"),
    ).not.toBeInTheDocument();
  });
});
