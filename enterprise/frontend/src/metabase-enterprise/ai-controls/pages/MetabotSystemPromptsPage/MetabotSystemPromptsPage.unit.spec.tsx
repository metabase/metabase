import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { setupAIControlsTenantSettingsEndpoint } from "__support__/server-mocks/metabot";
import { setupPagedTenantsEndpoint } from "__support__/server-mocks/tenant";
import { mockSettings } from "__support__/settings";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { PLUGIN_TENANTS, reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import {
  createMockMetabotTenantSettings,
  createMockSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import {
  MetabotChatPromptPage,
  NaturalLanguagePromptPage,
  SqlGenerationPromptPage,
} from "./MetabotSystemPromptsPage";

type SystemPromptSettingKey =
  | "metabot-chat-system-prompt"
  | "metabot-nlq-system-prompt"
  | "metabot-sql-system-prompt";

const PAGES = [
  {
    Component: MetabotChatPromptPage,
    settingKey: "metabot-chat-system-prompt" as const,
    title: "AI chat prompt instructions",
  },
  {
    Component: NaturalLanguagePromptPage,
    settingKey: "metabot-nlq-system-prompt" as const,
    title: "Natural language query prompt instructions",
  },
  {
    Component: SqlGenerationPromptPage,
    settingKey: "metabot-sql-system-prompt" as const,
    title: "SQL generation prompt instructions",
  },
];

async function setup({
  Component,
  settingKey,
  title,
  settingValue = "",
}: {
  Component: React.ComponentType;
  settingKey: SystemPromptSettingKey;
  title: string;
  settingValue?: string | null;
}) {
  setupPropertiesEndpoints(
    createMockSettings({
      [settingKey]: settingValue,
    }),
  );
  setupSettingsEndpoints([]);
  setupUpdateSettingEndpoint();

  const view = renderWithProviders(
    <>
      <Component />
      <UndoListing />
    </>,
  );
  const textarea = await screen.findByRole("textbox", { name: title });
  // Wait for the hook to hydrate inputValue from the loaded setting.
  await waitFor(() => expect(textarea).toHaveValue(settingValue ?? ""));
  return { ...view, textarea };
}

function getUpdateCallsFor(settingKey: SystemPromptSettingKey) {
  return fetchMock.callHistory.calls(`path:/api/setting/${settingKey}`, {
    method: "PUT",
  });
}

describe("MetabotSystemPromptsPage", () => {
  describe.each(PAGES)("$title", ({ Component, settingKey, title }) => {
    it("renders the page with the existing prompt value", async () => {
      const { textarea } = await setup({
        Component,
        settingKey,
        title,
        settingValue: "Existing value",
      });

      expect(screen.getByText(title)).toBeInTheDocument();
      expect(textarea).toHaveValue("Existing value");
    });

    it("saves the prompt to its own setting on blur", async () => {
      const { textarea } = await setup({ Component, settingKey, title });

      await userEvent.type(textarea, "Always use uppercase SQL keywords.");
      fireEvent.blur(textarea);

      await waitFor(() =>
        expect(getUpdateCallsFor(settingKey)).toHaveLength(1),
      );
      const [call] = getUpdateCallsFor(settingKey);
      expect(await call?.request?.json()).toEqual({
        value: "Always use uppercase SQL keywords.",
      });
    });
  });

  describe("MetabotChatPromptPage save behavior", () => {
    const chatPage = PAGES[0];
    const getChatSaves = () => getUpdateCallsFor(chatPage.settingKey);

    it("saves on blur and shows a 'Changes saved' toast", async () => {
      const { textarea } = await setup(chatPage);

      await userEvent.type(textarea, "Be concise");
      fireEvent.blur(textarea);

      await waitFor(() => expect(getChatSaves()).toHaveLength(1));
      const [call] = getChatSaves();
      expect(await call?.request?.json()).toEqual({ value: "Be concise" });
      expect(await screen.findByText("Changes saved")).toBeInTheDocument();
    });

    it("does not save if the user types and reverts before blurring", async () => {
      const { textarea } = await setup({
        ...chatPage,
        settingValue: "Existing prompt",
      });

      await userEvent.click(textarea);
      await userEvent.type(textarea, "x{Backspace}");
      fireEvent.blur(textarea);

      expect(getChatSaves()).toHaveLength(0);
    });

    it("does not save if only the leading/trailing whitespace changes", async () => {
      const { textarea } = await setup({ ...chatPage, settingValue: "hello" });

      await userEvent.click(textarea);
      await userEvent.type(textarea, "   ");
      fireEvent.blur(textarea);

      expect(getChatSaves()).toHaveLength(0);
    });

    it("trims leading and trailing whitespace before saving", async () => {
      const { textarea } = await setup(chatPage);

      await userEvent.type(textarea, "  hello world  ");
      fireEvent.blur(textarea);

      await waitFor(() => expect(getChatSaves()).toHaveLength(1));
      const [call] = getChatSaves();
      expect(await call?.request?.json()).toEqual({ value: "hello world" });
    });

    it("saves each distinct value across consecutive edit cycles", async () => {
      const { textarea } = await setup(chatPage);

      await userEvent.type(textarea, "First");
      fireEvent.blur(textarea);
      await waitFor(() => expect(getChatSaves()).toHaveLength(1));

      await userEvent.type(textarea, " edit");
      fireEvent.blur(textarea);
      await waitFor(() => expect(getChatSaves()).toHaveLength(2));

      const calls = getChatSaves();
      expect(await calls[0]?.request?.json()).toEqual({ value: "First" });
      expect(await calls[1]?.request?.json()).toEqual({ value: "First edit" });
    });

    it("toggles the beforeunload guard with the dirty state", async () => {
      const { textarea } = await setup(chatPage);

      await userEvent.type(textarea, "Pending");

      const dirtyEvent = new Event("beforeunload", { cancelable: true });
      window.dispatchEvent(dirtyEvent);
      expect(dirtyEvent.defaultPrevented).toBe(true);

      fireEvent.blur(textarea);
      await waitFor(() => expect(getChatSaves()).toHaveLength(1));

      const cleanEvent = new Event("beforeunload", { cancelable: true });
      window.dispatchEvent(cleanEvent);
      expect(cleanEvent.defaultPrevented).toBe(false);
    });

    it("saves a pending edit when the page unmounts", async () => {
      // Covers SPA navigation away mid-edit (e.g. browser back), where blur
      // never fires on the focused textarea.
      const { textarea, unmount } = await setup(chatPage);

      await userEvent.type(textarea, "Half-typed");
      unmount();

      await waitFor(() => expect(getChatSaves()).toHaveLength(1));
    });
  });

  describe("tabs", () => {
    const CHAT_PATH = "/admin/metabot/system-prompts/metabot-chat";
    const TENANTS = Array.from({ length: 30 }, (_, index) =>
      createMockTenant({
        id: index + 1,
        name: `Tenant ${index + 1}`,
        slug: `tenant-${index + 1}`,
      }),
    );

    type TabsSetupOpts = {
      initialRoute?: string;
      hasTenantsFeature?: boolean;
      isUsingTenants?: boolean;
    };

    async function setupTabs({
      initialRoute = CHAT_PATH,
      hasTenantsFeature = true,
      isUsingTenants = true,
    }: TabsSetupOpts = {}) {
      PLUGIN_TENANTS.isEnabled = hasTenantsFeature;
      const settings = createMockSettings({
        "metabot-chat-system-prompt": "Text for all users",
        "use-tenants": isUsingTenants,
      });
      setupPropertiesEndpoints(settings);
      setupSettingsEndpoints([]);
      setupUpdateSettingEndpoint();
      setupPagedTenantsEndpoint(TENANTS);
      setupAIControlsTenantSettingsEndpoint([
        createMockMetabotTenantSettings({
          tenant_id: 1,
          chat_system_prompt: "Chat text of tenant 1",
          nlq_system_prompt: "NLQ text of tenant 1",
        }),
        createMockMetabotTenantSettings({
          tenant_id: 2,
          sql_system_prompt: "SQL text of tenant 2",
        }),
      ]);

      const { router } = renderWithProviders(
        <Route path="/admin/metabot/system-prompts">
          <Route path="metabot-chat" element={<MetabotChatPromptPage />} />
          <Route
            path="natural-language-queries"
            element={<NaturalLanguagePromptPage />}
          />
          <Route path="sql-generation" element={<SqlGenerationPromptPage />} />
          <Route
            path="metabot-chat/tenants/:tenantId"
            element={<div>Editor page</div>}
          />
        </Route>,
        {
          withRouter: true,
          initialRoute,
          storeInitialState: { settings: mockSettings(settings) },
        },
      );
      const getUrl = () =>
        `${router?.location.pathname}${router?.location.search}`;

      await screen.findByRole("heading", { level: 1 });
      return { router, getUrl };
    }

    const openTenantsTab = () =>
      userEvent.click(screen.getByRole("tab", { name: "Specific tenants" }));
    const findRow = (tenantName: string) =>
      screen.findByRole("row", { name: new RegExp(`^${tenantName}\\b`) });

    afterEach(() => {
      reinitialize();
    });

    it.each([
      {
        condition: "the tenants feature is missing",
        opts: { hasTenantsFeature: false },
      },
      { condition: "tenants are off", opts: { isUsingTenants: false } },
    ])(
      "shows only the editor and keeps the URL when $condition",
      async ({ opts }) => {
        const { getUrl } = await setupTabs({
          ...opts,
          initialRoute: `${CHAT_PATH}?tab=specific-tenants`,
        });

        expect(screen.getByRole("textbox")).toHaveValue("Text for all users");
        expect(screen.queryByRole("tab")).not.toBeInTheDocument();
        expect(getUrl()).toBe(`${CHAT_PATH}?tab=specific-tenants`);
      },
    );

    it("opens on All users, and lists the instructions of each tenant in the other tab", async () => {
      const { getUrl } = await setupTabs();

      expect(screen.getByRole("tab", { name: "All users" })).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(
        screen.getByRole("textbox", { name: "AI chat prompt instructions" }),
      ).toHaveValue("Text for all users");

      await openTenantsTab();

      expect(await findRow("Tenant 1")).toHaveTextContent(
        "Chat text of tenant 1",
      );
      expect(await findRow("Tenant 2")).toHaveTextContent("None");
      expect(
        screen
          .getAllByRole("columnheader")
          .map(({ textContent }) => textContent),
      ).toEqual(["Tenant", "Instructions"]);
      expect(getUrl()).toBe(`${CHAT_PATH}?tab=specific-tenants`);
    });

    it.each([
      {
        path: "/admin/metabot/system-prompts/natural-language-queries",
        expected: ["NLQ text of tenant 1", "None"],
      },
      {
        path: "/admin/metabot/system-prompts/sql-generation",
        expected: ["None", "SQL text of tenant 2"],
      },
    ])("lists the texts of its own prompt at $path", async (page) => {
      await setupTabs({ initialRoute: `${page.path}?tab=specific-tenants` });

      expect(await findRow("Tenant 1")).toHaveTextContent(page.expected[0]);
      expect(await findRow("Tenant 2")).toHaveTextContent(page.expected[1]);
    });

    it("keeps unsaved text of all users when the admin switches tabs", async () => {
      await setupTabs();

      await userEvent.type(screen.getByRole("textbox"), "!");
      await openTenantsTab();
      await findRow("Tenant 1");
      await userEvent.click(screen.getByRole("tab", { name: "All users" }));

      expect(
        screen.getByRole("textbox", { name: "AI chat prompt instructions" }),
      ).toHaveValue("Text for all users!");
      expect(getUpdateCallsFor("metabot-chat-system-prompt")).toHaveLength(1);
    });

    it("pages and searches, and a new search goes back to the first page", async () => {
      const { getUrl } = await setupTabs({
        initialRoute: `${CHAT_PATH}?tab=specific-tenants`,
      });

      await findRow("Tenant 25");
      await userEvent.click(screen.getByRole("button", { name: "Next page" }));
      expect(await findRow("Tenant 26")).toBeInTheDocument();
      expect(getUrl()).toBe(`${CHAT_PATH}?page=1&tab=specific-tenants`);

      const search = screen.getByPlaceholderText("Search tenants");
      await userEvent.type(search, "tenant ");
      await waitFor(() =>
        expect(getUrl()).toBe(`${CHAT_PATH}?query=tenant&tab=specific-tenants`),
      );
      // the trimmed URL must not remove the space that the admin just typed
      expect(search).toHaveValue("tenant ");

      await userEvent.type(search, "3");
      expect(await findRow("Tenant 30")).toBeInTheDocument();
      // the header, Tenant 3 and Tenant 30
      await waitFor(() => expect(screen.getAllByRole("row")).toHaveLength(3));
    });

    it("opens a tenant from a row and returns to the same tab, search and page", async () => {
      const listUrl = `${CHAT_PATH}?page=1&query=tenant&tab=specific-tenants`;
      const { router, getUrl } = await setupTabs({ initialRoute: listUrl });

      await userEvent.click(await findRow("Tenant 30"));

      expect(await screen.findByText("Editor page")).toBeInTheDocument();
      expect(getUrl()).toBe(
        `${CHAT_PATH}/tenants/30?page=1&query=tenant&tab=specific-tenants`,
      );

      act(() => router?.back());

      expect(await findRow("Tenant 30")).toBeInTheDocument();
      expect(screen.getByPlaceholderText("Search tenants")).toHaveValue(
        "tenant",
      );
      expect(getUrl()).toBe(listUrl);
    });
  });
});
