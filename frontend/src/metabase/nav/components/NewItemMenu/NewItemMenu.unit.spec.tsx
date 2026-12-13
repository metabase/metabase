import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ComponentProps } from "react";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupDatabasesEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderWithProviders, screen } from "__support__/ui";
import type { NewDashboardModal } from "metabase/common/CreateDashboard/NewDashboardModal";
import { Route } from "metabase/router";
import type { Database, UserMetabotPermissions } from "metabase-types/api";
import {
  createMockUser,
  createMockUserMetabotPermissions,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { NewItemMenu } from "./NewItemMenu";

jest.mock("metabase/common/CreateDashboard/NewDashboardModal", () => ({
  NewDashboardModal: ({
    onClose,
  }: ComponentProps<typeof NewDashboardModal>) => (
    <div role="dialog" aria-label="New dashboard">
      <button onClick={onClose}>Cancel</button>
    </div>
  ),
}));

type SetupOpts = {
  databases?: Database[];
  canWrite?: boolean;
  canCreateQueries?: boolean;
  canCreateNativeQueries?: boolean;
  isConfigured?: boolean;
  metabotPermissions?: Partial<UserMetabotPermissions>;
};

const SAMPLE_DATABASE = createSampleDatabase();

async function setup({
  databases = [SAMPLE_DATABASE],
  canWrite = true,
  canCreateQueries = true,
  canCreateNativeQueries = canCreateQueries,
  isConfigured = true,
  metabotPermissions,
}: SetupOpts = {}) {
  const settings = mockSettings({
    "llm-metabot-configured?": isConfigured,
    "metabot-enabled?": true,
  });

  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions(metabotPermissions),
  );
  setupDatabasesEndpoints(databases);
  setupEnterprisePlugins();

  const { store } = renderWithProviders(
    <>
      <Route
        path="/"
        element={<NewItemMenu trigger={<button>New</button>} />}
      />
      <Route path="*" element={null} />
    </>,
    {
      withRouter: true,
      storeInitialState: createMockState({
        settings,
        currentUser: createMockUser({
          permissions: createMockUserPermissions({
            can_create_queries: canCreateQueries,
            can_create_native_queries: canCreateNativeQueries,
          }),
          can_write_any_collection: canWrite,
        }),
      }),
    },
  );
  await userEvent.click(await screen.findByText("New"));

  return { store };
}

describe("NewItemMenu", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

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
      await setup({ canCreateQueries: false });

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
      await setup({ canCreateQueries: false, canCreateNativeQueries: true });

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
      await setup({ canCreateQueries: true, canCreateNativeQueries: false });

      expect(
        screen.getByRole("menuitem", { name: /Question$/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /SQL query$/ }),
      ).not.toBeInTheDocument();
    });

    it("shows AI exploration when NLQ access exists but AI is not configured", async () => {
      await setup({ isConfigured: false });

      expect(await screen.findByText("AI exploration")).toBeInTheDocument();
    });

    it("hides AI exploration without NLQ access", async () => {
      await setup({ metabotPermissions: { "metabot-nlq": "no" } });
      await act(() => fetchMock.callHistory.flush(true));

      expect(await screen.findByText("Question")).toBeInTheDocument();
      expect(screen.queryByText("AI exploration")).not.toBeInTheDocument();
    });

    it("hides dashboard and document creation without collection write access", async () => {
      await setup({ canWrite: false });
      expect(await screen.findByText("Question")).toBeInTheDocument();
      expect(await screen.findByText("SQL query")).toBeInTheDocument();
      expect(screen.queryByText("Dashboard")).not.toBeInTheDocument();
      expect(screen.queryByText("Document")).not.toBeInTheDocument();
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
