import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import { setupAIControlsTenantSettingsEndpoint } from "__support__/server-mocks/metabot";
import { setupTenantEntpoints } from "__support__/server-mocks/tenant";
import { createMockSettingsState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { createMockSettings, createMockTenant } from "metabase-types/api/mocks";

import { getAiControlsRoutes } from "./routes";

interface SetupOpts {
  initialRoute: string;
  isUsingTenants?: boolean;
}

function setup({ initialRoute, isUsingTenants = false }: SetupOpts) {
  PLUGIN_TENANTS.isEnabled = isUsingTenants;
  setupPropertiesEndpoints(createMockSettings());
  setupSettingsEndpoints([]);
  setupTenantEntpoints([createMockTenant({ id: 5, name: "Acme" })]);
  setupAIControlsTenantSettingsEndpoint([]);

  renderWithProviders(
    <Route path="/admin/metabot">{getAiControlsRoutes()}</Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: {
        settings: createMockSettingsState({
          "llm-metabot-configured?": true,
          "use-tenants": isUsingTenants,
        }),
      },
    },
  );
}

describe("getAiControlsRoutes", () => {
  afterEach(() => {
    reinitialize();
  });

  it.each([
    {
      path: "/admin/metabot/system-prompts/metabot-chat",
      heading: "AI chat prompt instructions",
    },
    {
      path: "/admin/metabot/system-prompts/natural-language-queries",
      heading: "Natural language query prompt instructions",
    },
    {
      path: "/admin/metabot/system-prompts/sql-generation",
      heading: "SQL generation prompt instructions",
    },
  ])("renders the $heading page at $path", async ({ path, heading }) => {
    setup({ initialRoute: path });

    expect(
      await screen.findByRole("heading", { name: heading, level: 1 }),
    ).toBeInTheDocument();
  });

  it.each([
    {
      path: "/admin/metabot/system-prompts/metabot-chat/tenants/5",
      label: "AI chat prompt instructions for Acme",
    },
    {
      path: "/admin/metabot/system-prompts/natural-language-queries/tenants/5",
      label: "Natural language query prompt instructions for Acme",
    },
    {
      path: "/admin/metabot/system-prompts/sql-generation/tenants/5",
      label: "SQL generation prompt instructions for Acme",
    },
  ])("renders the $label editor at $path", async ({ path, label }) => {
    setup({ initialRoute: path, isUsingTenants: true });

    expect(
      await screen.findByRole("textbox", { name: label }),
    ).toBeInTheDocument();
  });

  it("renders the Metabot tools access page", async () => {
    setup({
      initialRoute: "/admin/metabot/usage-controls/metabot-tools-access",
      isUsingTenants: true,
    });

    expect(
      await screen.findByRole("heading", {
        name: "Metabot tools access",
        level: 1,
      }),
    ).toBeInTheDocument();
  });
});
