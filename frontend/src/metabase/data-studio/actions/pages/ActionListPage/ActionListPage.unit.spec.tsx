import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionsEndpoints,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionPermissionsGraphEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupGroupsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { newDataStudioAction, viewDatabases } from "metabase/urls";
import type {
  DataActionListItem,
  Database,
  EnterpriseSettings,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockDatabase,
  createMockHttpAction,
  createMockQueryAction,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { ActionListPage } from "./ActionListPage";

type SetupOpts = {
  databases?: Database[];
  actions?: DataActionListItem[];
  isAdmin?: boolean;
  remoteSyncType?: EnterpriseSettings["git-sync-type"];
  hasDataAppsFeature?: boolean;
};

// as the list answers it without the Data apps feature: no definition
const { http_action: _definition, ...LOCKED_HTTP_ACTION } =
  createMockHttpAction({
    id: 21,
    name: "requestDiscount",
    collection_id: null,
  });

const ACTIONS_DATABASE = createMockDatabase({
  native_permissions: "write",
  settings: { "database-enable-actions": true },
});

function setup({
  databases = [ACTIONS_DATABASE],
  actions = [],
  isAdmin = true,
  remoteSyncType,
  hasDataAppsFeature = false,
}: SetupOpts) {
  setupDatabasesEndpoints(databases);
  setupActionsEndpoints(actions);
  setupCollectionsEndpoints({
    collections: [
      createMockCollection({
        id: "root",
        name: "Root",
        namespace: "data-actions",
      }),
    ],
  });

  const state = createMockState({
    settings: mockSettings({
      "git-sync-type": remoteSyncType,
      "git-sync-enabled": remoteSyncType != null,
      "token-features": createMockTokenFeatures({
        remote_sync: remoteSyncType != null,
        "data-apps": hasDataAppsFeature,
      }),
    }),
    currentUser: createMockUser({ is_superuser: isAdmin }),
  });
  if (remoteSyncType != null) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }
  if (hasDataAppsFeature) {
    setupEnterpriseOnlyPlugin("data-apps");
  }

  renderWithProviders(
    <Route path="/data-studio/actions" element={<ActionListPage />} />,
    {
      withRouter: true,
      initialRoute: "/data-studio/actions",
      storeInitialState: state,
    },
  );
}

describe("ActionListPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  it("lists actions without a model at the top level, without a root row", async () => {
    setup({
      actions: [
        createMockQueryAction({
          id: 1,
          name: "Refund order",
          collection_id: null,
        }),
      ],
    });

    expect(await screen.findByText("Refund order")).toBeInTheDocument();
    expect(
      within(screen.getByTestId("library-page")).queryByText("Data actions"),
    ).not.toBeInTheDocument();
  });

  it("shows an empty state with a link to a new action in place of the table when there are no actions", async () => {
    setup({});

    const emptyState = await screen.findByTestId("entity-empty-state");
    expect(within(emptyState).getByText("No actions yet")).toBeInTheDocument();
    expect(
      within(emptyState).getByText("Queries that change data"),
    ).toBeInTheDocument();
    expect(
      within(emptyState).getByRole("link", { name: "New action" }),
    ).toHaveAttribute("href", newDataStudioAction());
    expect(
      screen.queryByRole("columnheader", { name: "Name" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("checkbox", { name: "Select all" }),
    ).not.toBeInTheDocument();
  });

  it("does not offer anything from the empty state in remote sync read-only mode", async () => {
    setup({ remoteSyncType: "read-only" });

    const emptyState = await screen.findByTestId("entity-empty-state");
    expect(
      within(emptyState).getByText("Queries that change data"),
    ).toBeInTheDocument();
    expect(within(emptyState).queryByRole("link")).not.toBeInTheDocument();
  });

  it("offers new actions and collections with native write on an actions-enabled database", async () => {
    setup({});

    await userEvent.click(await screen.findByRole("button", { name: /New/ }));

    expect(
      screen.getAllByRole("menuitem").map((item) => item.textContent),
    ).toEqual(["Table", "SQL query", "Collection"]);
  });

  it("opens a table picker to create an action from a table", async () => {
    setup({});
    const collection = createMockCollection({ id: 1 });
    setupCollectionByIdEndpoint({ collections: [collection] });
    setupCollectionItemsEndpoint({ collection, collectionItems: [] });

    await userEvent.click(await screen.findByRole("button", { name: /New/ }));
    await userEvent.click(screen.getByRole("menuitem", { name: /Table/ }));

    expect(
      await screen.findByText("Pick a table for the action"),
    ).toBeInTheDocument();
  });

  it("tells non-admins that only admins can create actions, and offers them nothing", async () => {
    setup({ isAdmin: false });

    const emptyState = await screen.findByTestId("entity-empty-state");
    expect(
      within(emptyState).getByText(
        "Actions are queries that change data. Only admins can create them.",
      ),
    ).toBeInTheDocument();
    expect(within(emptyState).queryByRole("link")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /New/ }),
    ).not.toBeInTheDocument();
  });

  it("shows HTTP actions as locked rows without the feature, with no link and no checkbox", async () => {
    setup({ actions: [LOCKED_HTTP_ACTION] });

    await screen.findByText("requestDiscount");
    const row = screen.getByRole("row", { name: /requestDiscount/ });
    expect(within(row).queryByRole("link")).not.toBeInTheDocument();
    expect(within(row).getByRole("checkbox")).toBeDisabled();
  });

  it("shows an HTTP action, linking to its page, with the feature", async () => {
    setup({
      actions: [
        createMockHttpAction({
          id: 21,
          name: "requestDiscount",
          collection_id: null,
        }),
      ],
      hasDataAppsFeature: true,
    });

    const link = await screen.findByRole("link", { name: /requestDiscount/ });
    expect(link).toHaveAttribute("href", "/data-studio/actions/21");
  });

  it("sends admins to the databases to turn on data actions without an actions-enabled database, and still links to the archive", async () => {
    setup({
      databases: [
        createMockDatabase({
          native_permissions: "write",
          settings: { "database-enable-actions": false },
        }),
      ],
    });

    const emptyState = await screen.findByTestId("entity-empty-state");
    expect(
      within(emptyState).getByText(
        "Actions are queries that change data. To create one, first turn on data actions for a database in its settings.",
      ),
    ).toBeInTheDocument();
    expect(
      within(emptyState).getByRole("link", { name: "Go to databases" }),
    ).toHaveAttribute("href", viewDatabases());
    expect(
      screen.queryByRole("button", { name: /New/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "New action" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Data action options" }),
    );
    expect(
      screen.getByRole("menuitem", { name: /View archived actions/ }),
    ).toBeInTheDocument();
  });

  it.each([undefined, "read-only"] as const)(
    "opens the permissions of the data actions root from the page menu with remote sync %s",
    async (remoteSyncType) => {
      setupGroupsEndpoint([]);
      setupCollectionPermissionsGraphEndpoint({ revision: 1, groups: {} });
      setup({ remoteSyncType });

      await userEvent.click(
        await screen.findByRole("button", { name: "Data action options" }),
      );
      await userEvent.click(
        screen.getByRole("menuitem", { name: /Change permissions/ }),
      );

      expect(
        await within(screen.getByRole("dialog")).findByRole("heading", {
          name: "Permissions for Root",
        }),
      ).toBeInTheDocument();
    },
  );

  it("does not offer non-admins to change the permissions of data actions", async () => {
    setup({ isAdmin: false });

    await userEvent.click(
      await screen.findByRole("button", { name: "Data action options" }),
    );

    expect(
      screen.getByRole("menuitem", { name: /View archived actions/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Change permissions/ }),
    ).not.toBeInTheDocument();
  });
});
