import userEvent from "@testing-library/user-event";
import type { RouteResponse } from "fetch-mock";

import { countRequests, findRequests } from "__support__/server-mocks";
import {
  setupAIControlsTenantSettingsEndpoint,
  setupAIControlsTenantToolsEndpoint,
  setupLlmModelsEndpoint,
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
  within,
} from "__support__/ui";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import type { MetabotTenantSettings } from "metabase-types/api";
import {
  createMockLlmConnectionModels,
  createMockLlmModel,
  createMockMetabotTenantSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import { TenantPage } from "./TenantPage";

const ACME = createMockTenant({ id: 1, name: "Acme", slug: "acme" });
const GLOBEX = createMockTenant({ id: 2, name: "Globex", slug: "globex" });
const MISSING_TENANT_ID = 99;

const LIST_PATH = "/admin/metabot/tenants";

const CHAT_LABEL = "AI chat prompt instructions for Acme";
const NLQ_LABEL = "Natural language query prompt instructions for Acme";
const SQL_LABEL = "SQL generation prompt instructions for Acme";

const PROMPTS = [
  { column: "chat_system_prompt", label: CHAT_LABEL },
  { column: "nlq_system_prompt", label: NLQ_LABEL },
  { column: "sql_system_prompt", label: SQL_LABEL },
] as const;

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
    models: [createMockLlmModel({ id: "large", display_name: "Large" })],
  }),
];

const ACME_SETTINGS = createMockMetabotTenantSettings({
  tenant_id: ACME.id,
  default_model: "eu/large",
  mini_model: "main/haiku",
  chat_system_prompt: "Old chat text",
  nlq_system_prompt: "Old nlq text",
  sql_system_prompt: "Old sql text",
  disabled_tools: ["run_query"],
});

type SetupOpts = {
  initialRoute?: string;
  tenantSettings?: MetabotTenantSettings[] | number;
  updateResponse?: RouteResponse;
  hasTenantsFeature?: boolean;
  isUsingTenants?: boolean;
};

function setup({
  initialRoute = `${LIST_PATH}/${ACME.id}`,
  tenantSettings = [],
  updateResponse = createMockMetabotTenantSettings({ tenant_id: ACME.id }),
  hasTenantsFeature = true,
  isUsingTenants = true,
}: SetupOpts = {}) {
  PLUGIN_TENANTS.isEnabled = hasTenantsFeature;
  setupMissingTenantEndpoint(MISSING_TENANT_ID);
  setupTenantEntpoints([ACME, GLOBEX]);
  setupLlmModelsEndpoint(CONNECTION_MODELS);
  setupAIControlsTenantToolsEndpoint([
    { name: "run_query", description: "Run a query and read its rows." },
    { name: "search", description: "Search for content." },
  ]);
  setupAIControlsTenantSettingsEndpoint(tenantSettings);
  setupUpdateAIControlsTenantSettingsEndpoint(updateResponse);

  const { router } = renderWithProviders(
    <Route path="/admin/metabot">
      <Route index element={<div>AI settings page</div>} />
      <Route path="tenants" element={<div>List page</div>} />
      <Route path="tenants/:tenantId" element={<TenantPage />} />
    </Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: {
        settings: mockSettings({
          "use-tenants": isUsingTenants,
          "llm-metabot-provider": "main/opus",
          "llm-mini-model": "main/haiku",
        }),
      },
    },
  );
  const getUrl = () => `${router?.location.pathname}${router?.location.search}`;
  return { router, getUrl };
}

/** Makes the next save succeed, and the server keep `settings`. */
function setupSave(settings: MetabotTenantSettings) {
  setupUpdateAIControlsTenantSettingsEndpoint(settings);
  setupAIControlsTenantSettingsEndpoint([settings]);
}

const findEditor = (label = CHAT_LABEL) =>
  screen.findByRole("textbox", { name: label });

async function replaceText(label: string, text: string) {
  const editor = await findEditor(label);
  await userEvent.clear(editor);
  await userEvent.type(editor, text);
  fireEvent.blur(editor);
}

const getModelSelect = (label: string) =>
  screen.getByRole("combobox", { name: label });

async function findModelSelect(label: string) {
  await screen.findByRole("combobox", { name: label });
  await waitFor(() => expect(getModelSelect(label)).toBeEnabled());
  return getModelSelect(label);
}

async function pickModel(label: string, model: string) {
  await userEvent.click(await findModelSelect(label));
  const listbox = await screen.findByRole("listbox");
  await userEvent.click(within(listbox).getByRole("option", { name: model }));
}

const getToolCheckbox = (toolName: string) =>
  screen.getByRole("checkbox", { name: `Allow ${toolName} for Acme` });
const findToolCheckbox = (toolName: string) =>
  screen.findByRole("checkbox", { name: `Allow ${toolName} for Acme` });

const findSaves = async () =>
  (await findRequests("PUT")).map(({ url, body }) => ({
    tenantId: Number(url.split("/").at(-1)),
    body,
  }));

describe("TenantPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("shows the stored values of the tenant in three cards", async () => {
    setup({
      tenantSettings: [
        createMockMetabotTenantSettings({
          tenant_id: GLOBEX.id,
          chat_system_prompt: "Globex text",
          disabled_tools: ["search"],
        }),
        ACME_SETTINGS,
      ],
    });

    expect(await findModelSelect("Default model")).toHaveValue("EU · Large");
    expect(getModelSelect("Mini model")).toHaveValue("Main · Haiku");
    expect(await findEditor(CHAT_LABEL)).toHaveValue("Old chat text");
    expect(await findEditor(NLQ_LABEL)).toHaveValue("Old nlq text");
    expect(await findEditor(SQL_LABEL)).toHaveValue("Old sql text");
    expect(await findToolCheckbox("run_query")).not.toBeChecked();
    expect(getToolCheckbox("search")).toBeChecked();

    expect(
      screen.getByRole("heading", { name: "Acme", level: 1 }),
    ).toBeInTheDocument();
    expect(
      screen
        .getAllByRole("heading", { level: 2 })
        .map(({ textContent }) => textContent),
    ).toEqual(["Models", "System prompts", "Tools"]);
  });

  describe("models", () => {
    it("saves a picked model at once, and sends only that model", async () => {
      setup({ tenantSettings: [ACME_SETTINGS] });
      await findModelSelect("Default model");
      setupSave({ ...ACME_SETTINGS, default_model: "main/opus" });

      await pickModel("Default model", "Opus");

      await waitFor(() =>
        expect(getModelSelect("Default model")).toHaveValue("Main · Opus"),
      );
      expect(await findSaves()).toEqual([
        { tenantId: ACME.id, body: { default_model: "main/opus" } },
      ]);
    });

    it("sends null when a model is cleared, and says which model is used then", async () => {
      setup({
        tenantSettings: [{ ...ACME_SETTINGS, default_model: null }],
      });
      const miniModel = await findModelSelect("Mini model");
      expect(getModelSelect("Default model")).toHaveAttribute(
        "placeholder",
        "Internal: Opus",
      );
      setupSave({ ...ACME_SETTINGS, default_model: null, mini_model: null });

      // the only select with a value, and so with a clear button, which has no name
      await userEvent.click(
        screen.getByRole("button", { name: "", hidden: true }),
      );

      await waitFor(() => expect(miniModel).toHaveValue(""));
      expect(miniModel).toHaveAttribute("placeholder", "Internal: Haiku");
      expect(await findSaves()).toEqual([
        { tenantId: ACME.id, body: { mini_model: null } },
      ]);
    });

    it("shows the server's message and the old model when a save fails", async () => {
      setup({
        tenantSettings: [ACME_SETTINGS],
        updateResponse: { status: 400, body: { message: "Unsupported model" } },
      });

      await pickModel("Default model", "Opus");

      expect(await screen.findByText("Unsupported model")).toBeInTheDocument();
      expect(getModelSelect("Default model")).toHaveValue("EU · Large");
      expect(getModelSelect("Default model")).toBeEnabled();
    });

    it("shows the reference and an error when the connection is gone", async () => {
      setup({
        tenantSettings: [{ ...ACME_SETTINGS, default_model: "gone/large" }],
      });

      expect(await findModelSelect("Default model")).toHaveValue("gone/large");
      expect(
        screen.getAllByText("This model's connection no longer exists"),
      ).toHaveLength(1);
    });
  });

  describe("system prompts", () => {
    it.each(PROMPTS)(
      "saves $column on blur, and sends only that text",
      async ({ column, label }) => {
        setup({ tenantSettings: [ACME_SETTINGS] });

        const editor = await findEditor(label);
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
      setup({ tenantSettings: [ACME_SETTINGS] });

      const editor = await findEditor();
      await userEvent.type(editor, "x{Backspace}");
      fireEvent.blur(editor);

      expect(await findSaves()).toEqual([]);
      expect(screen.queryByText("Changes saved")).not.toBeInTheDocument();
    });

    it("removes the text when an editor is emptied", async () => {
      setup({ tenantSettings: [ACME_SETTINGS] });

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
      await act(() => router?.navigate(LIST_PATH));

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
      await act(() => router?.navigate(`${LIST_PATH}/${GLOBEX.id}`));

      expect(
        await findEditor("AI chat prompt instructions for Globex"),
      ).toHaveValue("Globex text");
      expect(await findSaves()).toEqual([
        { tenantId: ACME.id, body: { chat_system_prompt: "Acme text" } },
      ]);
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

    it("keeps the editors when the refetch after a save fails", async () => {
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
  });

  describe("tools", () => {
    it("saves a change at once, and sends only the tools", async () => {
      setup({ tenantSettings: [ACME_SETTINGS] });
      await findToolCheckbox("search");
      setupSave({ ...ACME_SETTINGS, disabled_tools: ["run_query", "search"] });

      await userEvent.click(getToolCheckbox("search"));

      await waitFor(() => expect(getToolCheckbox("search")).toBeEnabled());
      expect(getToolCheckbox("search")).not.toBeChecked();
      expect(await findSaves()).toEqual([
        {
          tenantId: ACME.id,
          body: { disabled_tools: ["run_query", "search"] },
        },
      ]);
    });

    it("keeps a disabled tool when the answer to an earlier save arrives late", async () => {
      const chatSave = defer<MetabotTenantSettings>();
      const nlqSave = defer<MetabotTenantSettings>();
      const stored = { ...ACME_SETTINGS, disabled_tools: null };
      const withChat = { ...stored, chat_system_prompt: "New chat text" };
      const withTool = { ...withChat, disabled_tools: ["search"] };
      setup({ tenantSettings: [stored], updateResponse: chatSave.promise });

      await findToolCheckbox("search");
      await replaceText(CHAT_LABEL, "New chat text");
      await waitFor(() => expect(countRequests("PUT")).toBe(1));

      setupUpdateAIControlsTenantSettingsEndpoint(withTool);
      await userEvent.click(getToolCheckbox("search"));
      await waitFor(() => expect(getToolCheckbox("search")).toBeEnabled());
      expect(getToolCheckbox("search")).not.toBeChecked();

      // while a save is on its way, no refetch corrects the page
      setupUpdateAIControlsTenantSettingsEndpoint(nlqSave.promise);
      await replaceText(NLQ_LABEL, "New nlq text");
      await waitFor(() => expect(countRequests("PUT")).toBe(3));

      // the state of the server before the tool was disabled
      chatSave.resolve(withChat);
      expect(await screen.findByText("Changes saved")).toBeInTheDocument();
      expect(getToolCheckbox("search")).not.toBeChecked();

      // the next click sends the whole list
      const withBoth = { ...withTool, disabled_tools: ["search", "run_query"] };
      setupSave({ ...withBoth, nlq_system_prompt: "New nlq text" });
      await userEvent.click(getToolCheckbox("run_query"));
      await waitFor(() => expect(countRequests("PUT")).toBe(4));

      nlqSave.resolve({ ...withTool, nlq_system_prompt: "New nlq text" });
      await waitFor(() => expect(getToolCheckbox("run_query")).toBeEnabled());
      expect(getToolCheckbox("run_query")).not.toBeChecked();
      expect(getToolCheckbox("search")).not.toBeChecked();
      expect((await findSaves()).at(-1)?.body).toEqual({
        disabled_tools: ["search", "run_query"],
      });
    });
  });

  it("shows no editor when the settings do not load", async () => {
    setup({ tenantSettings: 500 });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(screen.queryByRole("combobox")).not.toBeInTheDocument();
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
  });

  it("shows the error of the request for a tenant that does not exist", async () => {
    setup({ initialRoute: `${LIST_PATH}/${MISSING_TENANT_ID}` });

    expect(await screen.findByText("Not found.")).toBeInTheDocument();
    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(screen.getByRole("link", { name: /Tenants/ })).toBeInTheDocument();
  });

  it.each(["", "?page=1&query=ac"])(
    "links back to the list with the query string '%s'",
    async (search) => {
      const { getUrl } = setup({
        initialRoute: `${LIST_PATH}/${ACME.id}${search}`,
      });
      await findEditor();

      await userEvent.click(screen.getByRole("link", { name: /Tenants/ }));

      expect(await screen.findByText("List page")).toBeInTheDocument();
      expect(getUrl()).toBe(`${LIST_PATH}${search}`);
    },
  );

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
