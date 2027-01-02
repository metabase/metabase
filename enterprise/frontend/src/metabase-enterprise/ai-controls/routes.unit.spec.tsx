import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
} from "__support__/server-mocks";
import {
  setupAIControlsTenantSettingsEndpoint,
  setupAIControlsTenantToolsEndpoint,
  setupLlmModelsEndpoint,
} from "__support__/server-mocks/metabot";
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
  const settings = {
    "llm-metabot-configured?": true,
    "use-tenants": isUsingTenants,
  };
  setupPropertiesEndpoints(createMockSettings(settings));
  setupSettingsEndpoints([]);
  setupTenantEntpoints([createMockTenant({ id: 5, name: "Acme" })]);
  setupAIControlsTenantSettingsEndpoint([]);
  setupAIControlsTenantToolsEndpoint([]);
  setupLlmModelsEndpoint([]);

  renderWithProviders(
    <Route path="/admin/metabot">{getAiControlsRoutes()}</Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: {
        settings: createMockSettingsState(settings),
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
    { path: "/admin/metabot/tenants", heading: "Tenants" },
    { path: "/admin/metabot/tenants/5", heading: "Acme" },
  ])("renders the $heading page at $path", async ({ path, heading }) => {
    setup({ initialRoute: path, isUsingTenants: true });

    expect(
      await screen.findByRole("heading", { name: heading, level: 1 }),
    ).toBeInTheDocument();
  });
});
