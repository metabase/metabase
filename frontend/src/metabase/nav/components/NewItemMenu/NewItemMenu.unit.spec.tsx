import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupDashboardCreationEndpoints,
  setupDatabasesEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import type {
  CollectionId,
  Database,
  Settings,
  User,
  UserMetabotPermissionsResponse,
} from "metabase-types/api";
import {
  createMockSettings,
  createMockUser,
  createMockUserMetabotPermissions,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { NewItemMenu } from "./NewItemMenu";

type SetupOpts = {
  collectionId?: CollectionId;
  databases?: Database[];
  user?: User;
  settings?: Settings;
  metabotPermissions?: UserMetabotPermissionsResponse;
};

function setupMenu({
  collectionId,
  databases = [createSampleDatabase()],
  user = createMockUser({
    permissions: createMockUserPermissions({
      can_create_queries: true,
      can_create_native_queries: true,
    }),
    can_write_any_collection: true,
  }),
  settings = createMockSettings({
    "metabot-enabled?": true,
    "llm-metabot-configured?": true,
  }),
  metabotPermissions = createMockUserMetabotPermissions(),
}: SetupOpts = {}) {
  setupUserMetabotPermissionsEndpoint(metabotPermissions);
  setupDatabasesEndpoints(databases);
  setupDashboardCreationEndpoints();
  setupEnterprisePlugins();
  const { store } = renderWithProviders(
    <>
      <Route
        path="/"
        element={
          <>
            <h1>Page</h1>
            <NewItemMenu
              collectionId={collectionId}
              trigger={<button>New</button>}
            />
          </>
        }
      />
      <Route path="*" element={null} />
    </>,
    {
      withRouter: true,
      storeInitialState: createMockState({
        settings: mockSettings(settings),
        currentUser: user,
      }),
    },
  );
  return { store };
}

async function setup(opts?: SetupOpts) {
  const view = setupMenu(opts);
  await userEvent.click(await screen.findByText("New"));
  return view;
}

describe("NewItemMenu", () => {
  describe("item visibility", () => {
    it("renders the available menu items", async () => {
      await setup();
      expect(await screen.findByText("Question")).toBeInTheDocument();
      expect(await screen.findByText("SQL query")).toBeInTheDocument();
      expect(await screen.findByText("Dashboard")).toBeInTheDocument();
      expect(screen.getByText("Document")).toBeInTheDocument();
      expect(screen.queryByText("Metric")).not.toBeInTheDocument();
      expect(screen.queryByText("Collection")).not.toBeInTheDocument();
      expect(screen.queryByText("Model")).not.toBeInTheDocument();
      expect(screen.queryByText("Action")).not.toBeInTheDocument();
    });

    it("hides query creation for users without data permissions (metabase#22447)", async () => {
      await setup({
        user: createMockUser({
          permissions: createMockUserPermissions({
            can_create_queries: false,
            can_create_native_queries: false,
          }),
        }),
      });

      expect(
        await screen.findByRole("menuitem", { name: /Dashboard/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Question/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /SQL query/ }),
      ).not.toBeInTheDocument();
    });

    it("shows native queries without query-builder access", async () => {
      await setup({
        user: createMockUser({
          permissions: createMockUserPermissions({
            can_create_queries: false,
            can_create_native_queries: true,
          }),
        }),
      });

      expect(
        screen.getByRole("menuitem", { name: /SQL query$/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Question$/ }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: "AI exploration" }),
      ).not.toBeInTheDocument();
    });

    it("shows questions without native query access", async () => {
      await setup({
        user: createMockUser({
          permissions: createMockUserPermissions({
            can_create_queries: true,
            can_create_native_queries: false,
          }),
        }),
      });

      expect(
        screen.getByRole("menuitem", { name: /Question$/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /SQL query$/ }),
      ).not.toBeInTheDocument();
    });

    it("shows AI exploration when NLQ access exists but AI is not configured", async () => {
      await setup({
        settings: createMockSettings({
          "metabot-enabled?": true,
          "llm-metabot-configured?": false,
        }),
      });

      expect(await screen.findByText("AI exploration")).toBeInTheDocument();
    });

    it("hides AI exploration without NLQ access", async () => {
      await setup({
        metabotPermissions: createMockUserMetabotPermissions({
          "metabot-nlq": "no",
        }),
      });
      await act(() => fetchMock.callHistory.flush(true));

      expect(await screen.findByText("Question")).toBeInTheDocument();
      expect(screen.queryByText("AI exploration")).not.toBeInTheDocument();
    });

    it("hides dashboard and document creation without collection write access", async () => {
      await setup({
        user: createMockUser({
          can_write_any_collection: false,
          permissions: createMockUserPermissions({
            can_create_queries: true,
            can_create_native_queries: true,
          }),
        }),
      });
      expect(await screen.findByText("Question")).toBeInTheDocument();
      expect(await screen.findByText("SQL query")).toBeInTheDocument();
      expect(screen.queryByText("Dashboard")).not.toBeInTheDocument();
      expect(screen.queryByText("Document")).not.toBeInTheDocument();
    });
  });

  describe("trigger visibility", () => {
    it("hides the trigger when there is nothing to create", async () => {
      setupMenu({
        user: createMockUser({
          can_write_any_collection: false,
          permissions: createMockUserPermissions({
            can_create_queries: false,
            can_create_native_queries: false,
          }),
        }),
      });

      expect(await screen.findByText("Page")).toBeInTheDocument();
      expect(screen.queryByText("New")).not.toBeInTheDocument();
    });
  });

  describe("labels", () => {
    it("labels native queries for JSON databases", async () => {
      await setup({ databases: [createSampleDatabase({ engine: "mongo" })] });

      expect(
        await screen.findByRole("menuitem", { name: /Native query$/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /SQL query$/ }),
      ).not.toBeInTheDocument();
    });
  });

  describe("links", () => {
    it("links to question and document creation", async () => {
      await setup();

      expect(
        screen.getByRole("menuitem", { name: /Question$/ }),
      ).toHaveAttribute("href", expect.stringContaining("/question/notebook"));
      expect(
        screen.getByRole("menuitem", { name: /SQL query$/ }),
      ).toHaveAttribute("href", expect.stringContaining("/question#"));
      expect(
        screen.getByRole("menuitem", { name: /Document$/ }),
      ).toHaveAttribute("href", "/document/new");
    });

    it("links to document creation in the current collection", async () => {
      await setup({ collectionId: 5 });

      expect(
        screen.getByRole("menuitem", { name: /Document$/ }),
      ).toHaveAttribute("href", "/document/new?collectionId=5");
    });
  });

  describe("keyboard navigation", () => {
    it("supports navigating and activating items with the keyboard", async () => {
      await setup();

      await userEvent.keyboard("{ArrowDown}");

      expect(
        await screen.findByRole("menuitem", { name: /AI exploration/ }),
      ).toHaveFocus();

      await userEvent.keyboard("{ArrowDown}");

      expect(
        await screen.findByRole("menuitem", { name: /Question/ }),
      ).toHaveFocus();

      await userEvent.keyboard("{ArrowDown}");
      await userEvent.keyboard("{ArrowDown}");

      expect(
        await screen.findByRole("menuitem", { name: /Dashboard/ }),
      ).toHaveFocus();

      await userEvent.keyboard("{Enter}");

      expect(
        await screen.findByRole("dialog", { name: "New dashboard" }),
      ).toBeInTheDocument();
    });
  });

  describe("navbar visibility", () => {
    it.each(["Question", "SQL query", "Document"])(
      "closes the navbar when selecting %s",
      async (itemName) => {
        const { store } = await setup();
        expect(store.getState().app.isNavbarOpen).toBe(true);

        await userEvent.click(await screen.findByText(itemName));

        expect(store.getState().app.isNavbarOpen).toBe(false);
      },
    );

    it.each(["Question", "SQL query", "Document"])(
      "keeps the navbar open when selecting %s with a modifier key",
      async (itemName) => {
        const { store } = await setup();
        const user = userEvent.setup();

        await user.keyboard("{Meta>}");
        await user.click(await screen.findByText(itemName));
        await user.keyboard("{/Meta}");

        expect(store.getState().app.isNavbarOpen).toBe(true);
      },
    );

    it("keeps the navbar open when requesting a new dashboard", async () => {
      const { store } = await setup();
      await userEvent.click(await screen.findByText("Dashboard"));

      expect(store.getState().app.isNavbarOpen).toBe(true);
    });
  });

  describe("dashboard creation", () => {
    it("opens and closes dashboard creation", async () => {
      await setup();
      await userEvent.click(await screen.findByText("Dashboard"));
      expect(
        await screen.findByRole("dialog", { name: "New dashboard" }),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  });
});
