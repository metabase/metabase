import userEvent from "@testing-library/user-event";
import type { RouteResponse } from "fetch-mock";

import { findRequests } from "__support__/server-mocks";
import {
  setupAIControlsTenantSettingsEndpoint,
  setupUpdateAIControlsTenantSettingsEndpoint,
} from "__support__/server-mocks/metabot";
import {
  setupMissingTenantEndpoint,
  setupTenantEntpoints,
} from "__support__/server-mocks/tenant";
import { mockSettings } from "__support__/settings";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import type { MetabotTenantSettings } from "metabase-types/api";
import {
  createMockMetabotTenantSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import {
  TenantChatPromptPage,
  TenantNaturalLanguagePromptPage,
  TenantSqlGenerationPromptPage,
} from "./TenantPromptPage";

const ACME = createMockTenant({ id: 1, name: "Acme", slug: "acme" });
const GLOBEX = createMockTenant({ id: 2, name: "Globex", slug: "globex" });
const MISSING_TENANT_ID = 99;

const CHAT_PATH = "/admin/metabot/system-prompts/metabot-chat";
const CHAT_LABEL = "AI chat prompt instructions for Acme";

const PAGES = [
  {
    path: CHAT_PATH,
    column: "chat_system_prompt",
    label: CHAT_LABEL,
  },
  {
    path: "/admin/metabot/system-prompts/natural-language-queries",
    column: "nlq_system_prompt",
    label: "Natural language query prompt instructions for Acme",
  },
  {
    path: "/admin/metabot/system-prompts/sql-generation",
    column: "sql_system_prompt",
    label: "SQL generation prompt instructions for Acme",
  },
] as const;

type SetupOpts = {
  initialRoute?: string;
  tenantSettings?: MetabotTenantSettings[] | number;
  updateResponse?: RouteResponse;
  hasTenantsFeature?: boolean;
  isUsingTenants?: boolean;
};

function setup({
  initialRoute = `${CHAT_PATH}/tenants/1`,
  tenantSettings = [],
  updateResponse = createMockMetabotTenantSettings({ tenant_id: ACME.id }),
  hasTenantsFeature = true,
  isUsingTenants = true,
}: SetupOpts = {}) {
  PLUGIN_TENANTS.isEnabled = hasTenantsFeature;
  setupMissingTenantEndpoint(MISSING_TENANT_ID);
  setupTenantEntpoints([ACME, GLOBEX]);
  setupAIControlsTenantSettingsEndpoint(tenantSettings);
  setupUpdateAIControlsTenantSettingsEndpoint(updateResponse);

  return renderWithProviders(
    <Route path="/admin/metabot/system-prompts">
      <Route
        path="metabot-chat/tenants/:tenantId"
        element={<TenantChatPromptPage />}
      />
      <Route
        path="natural-language-queries/tenants/:tenantId"
        element={<TenantNaturalLanguagePromptPage />}
      />
      <Route
        path="sql-generation/tenants/:tenantId"
        element={<TenantSqlGenerationPromptPage />}
      />
      <Route path=":prompt" element={<div>List page</div>} />
    </Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: {
        settings: mockSettings({ "use-tenants": isUsingTenants }),
      },
    },
  );
}

const findEditor = (label = CHAT_LABEL) =>
  screen.findByRole("textbox", { name: label });

const findSaves = async () =>
  (await findRequests("PUT")).map(({ url, body }) => ({
    tenantId: Number(url.split("/").at(-1)),
    body,
  }));

describe("TenantPromptPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it.each(PAGES)(
    "edits only $column of the tenant at $path",
    async ({ path, column, label }) => {
      setup({
        initialRoute: `${path}/tenants/1`,
        tenantSettings: [
          createMockMetabotTenantSettings({
            tenant_id: ACME.id,
            chat_system_prompt: "Old chat_system_prompt",
            nlq_system_prompt: "Old nlq_system_prompt",
            sql_system_prompt: "Old sql_system_prompt",
          }),
        ],
      });

      const editor = await findEditor(label);
      expect(
        screen.getByRole("heading", { name: "Acme", level: 1 }),
      ).toBeInTheDocument();
      expect(editor).toHaveValue(`Old ${column}`);

      await userEvent.clear(editor);
      await userEvent.type(editor, "  Answer in French  ");
      expect(await findSaves()).toEqual([]);
      fireEvent.blur(editor);

      expect(await screen.findByText("Changes saved")).toBeInTheDocument();
      expect(await findSaves()).toEqual([
        { tenantId: ACME.id, body: { [column]: "Answer in French" } },
      ]);
    },
  );

  it("does not save without a change", async () => {
    setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          chat_system_prompt: "Be brief",
        }),
      ],
    });

    const editor = await findEditor();
    await userEvent.type(editor, "x{Backspace}");
    fireEvent.blur(editor);

    expect(await findSaves()).toEqual([]);
    expect(screen.queryByText("Changes saved")).not.toBeInTheDocument();
  });

  it("removes the text when the editor is emptied", async () => {
    setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: ACME.id,
          chat_system_prompt: "Be brief",
        }),
      ],
    });

    const editor = await findEditor();
    await userEvent.clear(editor);
    fireEvent.blur(editor);

    expect(await screen.findByText("Changes saved")).toBeInTheDocument();
    expect(await findSaves()).toEqual([
      { tenantId: ACME.id, body: { chat_system_prompt: null } },
    ]);
  });

  it("saves unsaved text when the admin leaves the page without a blur", async () => {
    const { router } = setup();

    await userEvent.type(await findEditor(), "Half-typed");
    await act(() => router?.navigate(CHAT_PATH));

    expect(screen.getByText("List page")).toBeInTheDocument();
    expect(await screen.findByText("Changes saved")).toBeInTheDocument();
    expect(await findSaves()).toEqual([
      { tenantId: ACME.id, body: { chat_system_prompt: "Half-typed" } },
    ]);
  });

  it("saves the text of one tenant and loads that of the other when the URL changes between them", async () => {
    const { router } = setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: GLOBEX.id,
          chat_system_prompt: "Globex text",
        }),
      ],
    });

    await userEvent.type(await findEditor(), "Acme text");
    await act(() => router?.navigate(`${CHAT_PATH}/tenants/2`));

    expect(
      await findEditor("AI chat prompt instructions for Globex"),
    ).toHaveValue("Globex text");
    expect(await findSaves()).toEqual([
      { tenantId: ACME.id, body: { chat_system_prompt: "Acme text" } },
    ]);
  });

  it("warns before the browser closes only while there is unsaved text", async () => {
    setup();
    const isCloseBlocked = () => {
      const event = new Event("beforeunload", { cancelable: true });
      window.dispatchEvent(event);
      return event.defaultPrevented;
    };

    const editor = await findEditor();
    expect(isCloseBlocked()).toBe(false);

    await userEvent.type(editor, "Pending");
    expect(isCloseBlocked()).toBe(true);

    fireEvent.blur(editor);
    expect(await screen.findByText("Changes saved")).toBeInTheDocument();
    expect(isCloseBlocked()).toBe(false);
  });

  it("shows the server's message when a save fails, and keeps the text", async () => {
    setup({ updateResponse: { status: 400, body: { message: "Too long" } } });

    const editor = await findEditor();
    await userEvent.type(editor, "Be brief");
    fireEvent.blur(editor);

    expect(await screen.findByText("Too long")).toBeInTheDocument();
    expect(screen.queryByText("Changes saved")).not.toBeInTheDocument();
    expect(editor).toHaveValue("Be brief");
  });

  it("keeps the editor when the refetch after a save fails", async () => {
    setup();

    const editor = await findEditor();
    setupAIControlsTenantSettingsEndpoint(500);
    await userEvent.type(editor, "Be brief");
    fireEvent.blur(editor);

    await waitFor(async () => {
      const requests = await findRequests("GET");
      expect(
        requests.filter(({ url }) => url.endsWith("/tenant-settings")),
      ).toHaveLength(2);
    });
    expect(await screen.findByText("Changes saved")).toBeInTheDocument();
    expect(editor).toBeInTheDocument();
    expect(editor).toHaveValue("Be brief");
  });

  it("shows no editor when the texts do not load", async () => {
    setup({ tenantSettings: 500 });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
  });

  it.each([
    {
      search: "?tab=specific-tenants&query=ac&page=1",
      expected: "?tab=specific-tenants&query=ac&page=1",
    },
    { search: "", expected: "?tab=specific-tenants" },
  ])(
    "links back to the list, from the query string '$search'",
    async ({ search, expected }) => {
      setup({ initialRoute: `${CHAT_PATH}/tenants/1${search}` });
      await findEditor();

      expect(
        screen.getByRole("link", { name: /Specific tenants/ }),
      ).toHaveAttribute("href", `${CHAT_PATH}${expected}`);
    },
  );

  it("shows the error of the request for a tenant that does not exist", async () => {
    setup({ initialRoute: `${CHAT_PATH}/tenants/${MISSING_TENANT_ID}` });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /Specific tenants/ }),
    ).toBeInTheDocument();
  });

  it.each([
    {
      condition: "the tenants feature is missing",
      opts: { hasTenantsFeature: false },
    },
    { condition: "tenants are off", opts: { isUsingTenants: false } },
  ])("leads to the prompt page when $condition", async ({ opts }) => {
    const { router } = setup(opts);

    expect(await screen.findByText("List page")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(CHAT_PATH);
  });
});
