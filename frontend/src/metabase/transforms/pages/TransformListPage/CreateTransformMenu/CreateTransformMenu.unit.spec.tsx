import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import {
  COMMON_DATABASE_FEATURES,
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockTokenFeatures,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { CreateTransformMenu } from "./CreateTransformMenu";

const USER = createMockUser({
  is_superuser: true,
  permissions: createMockUserPermissions({ can_create_transforms: true }),
});

type SetupOpts = {
  canCreateTransforms: boolean;
  isDataAnalyst?: boolean;
  isRemoteSyncReadOnly?: boolean;
};

function setup({
  canCreateTransforms,
  isDataAnalyst = true,
  isRemoteSyncReadOnly = false,
}: SetupOpts) {
  setupDatabasesEndpoints([createMockDatabase()]);
  renderWithProviders(<CreateTransformMenu />, {
    withRouter: true,
    storeInitialState: createMockState({
      currentUser: createMockUser({
        is_data_analyst: isDataAnalyst,
        permissions: createMockUserPermissions({
          can_create_transforms: canCreateTransforms,
        }),
      }),
      settings: mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
        "git-sync-enabled": isRemoteSyncReadOnly,
        "git-sync-type": isRemoteSyncReadOnly ? "read-only" : "read-write",
      }),
    }),
  });
}

describe("CreateTransformMenu", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  it("offers only folders to data analyst who cannot create transforms", async () => {
    setup({ canCreateTransforms: false });

    await userEvent.click(
      await screen.findByRole("button", { name: "Create a transform" }),
    );

    expect(
      await screen.findByRole("menuitem", { name: /SQL query/ }),
    ).toBeDisabled();
    expect(
      screen.getByRole("menuitem", { name: /Query builder/ }),
    ).toBeDisabled();
    expect(
      screen.getByRole("menuitem", { name: /Copy of a saved question/ }),
    ).toBeDisabled();
    expect(
      screen.getByRole("menuitem", { name: /Transform folder/ }),
    ).toBeEnabled();

    await userEvent.hover(screen.getByRole("menuitem", { name: /SQL query/ }));
    expect(
      await screen.findByText("You don't have permission to create transforms"),
    ).toBeInTheDocument();
  });

  it("offers transforms and folders to data analyst who can create transforms", async () => {
    setup({ canCreateTransforms: true });

    await userEvent.click(
      await screen.findByRole("button", { name: "Create a transform" }),
    );

    expect(
      await screen.findByRole("menuitem", { name: /SQL query/ }),
    ).toBeEnabled();
    expect(
      screen.getByRole("menuitem", { name: /Transform folder/ }),
    ).toBeEnabled();
  });

  it("disables button with read-only tooltip where synced content is read-only", async () => {
    setup({ canCreateTransforms: true, isRemoteSyncReadOnly: true });

    const button = await screen.findByRole("button", {
      name: "Create a transform",
    });
    expect(button).toBeDisabled();
    await userEvent.hover(button);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Transforms can't be created while synced content is read-only here",
    );
  });

  it("disables button with permission tooltip for user who is neither admin nor data analyst", async () => {
    setup({ canCreateTransforms: false, isDataAnalyst: false });

    const button = await screen.findByRole("button", {
      name: "Create a transform",
    });
    expect(button).toBeDisabled();
    await userEvent.hover(button);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "You don't have permission to create transforms",
    );
  });

  it("shows the SQL query item", async () => {
    setupDatabasesEndpoints([createMockDatabase()]);
    renderWithProviders(<CreateTransformMenu />, {
      withRouter: true,
      storeInitialState: createMockState({ currentUser: USER }),
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Create a transform" }),
    );

    expect(await screen.findByText("SQL query")).toBeInTheDocument();
  });

  it.each([
    { edition: "OSS", hasTransformFeature: false, showsPython: false },
    {
      edition: "Pro self-hosted",
      hasTransformFeature: true,
      showsPython: true,
    },
  ])(
    "shows the Python script item only outside OSS ($edition)",
    async ({ hasTransformFeature, showsPython }) => {
      setupDatabasesEndpoints([createMockDatabase()]);
      const state = createMockState({
        currentUser: USER,
        settings: mockSettings({
          "transforms-enabled": true,
          "token-features": createMockTokenFeatures({
            "transforms-basic": hasTransformFeature,
          }),
        }),
      });
      renderWithProviders(<CreateTransformMenu />, {
        withRouter: true,
        storeInitialState: state,
      });

      await userEvent.click(
        await screen.findByRole("button", { name: "Create a transform" }),
      );

      expect(
        await screen.findByRole("menuitem", { name: /Query builder/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryAllByRole("menuitem", { name: /Python/ }),
      ).toHaveLength(showsPython ? 1 : 0);
    },
  );

  it("does not allow copying a question or a model based on the Sample Database", async () => {
    const WRITABLE_DB_ID = 2;
    const transformFeatures = [
      ...COMMON_DATABASE_FEATURES,
      "schemas" as const,
      "transforms/table" as const,
    ];
    // Everything but `is_sample` would make the Sample Database usable for transforms.
    const sampleDatabase = createSampleDatabase({
      features: transformFeatures,
      transforms_permissions: "write",
    });
    const writableDatabase = createMockDatabase({
      id: WRITABLE_DB_ID,
      name: "Writable Postgres12",
      engine: "postgres",
      features: transformFeatures,
      transforms_permissions: "write",
    });
    const root = createMockCollection(ROOT_COLLECTION);

    mockGetBoundingClientRect();
    setupDatabasesEndpoints([sampleDatabase, writableDatabase]);
    setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
    setupSearchEndpoints([]);
    setupCollectionByIdEndpoint({ collections: [root] });
    setupCollectionItemsEndpoint({
      collection: root,
      collectionItems: [
        createMockCollectionItem({
          id: 1,
          name: "Test question",
          model: "card",
          collection_id: null,
          database_id: SAMPLE_DB_ID,
        }),
        createMockCollectionItem({
          id: 2,
          name: "Test model",
          model: "dataset",
          collection_id: null,
          database_id: SAMPLE_DB_ID,
        }),
        createMockCollectionItem({
          id: 3,
          name: "Writable question",
          model: "card",
          collection_id: null,
          database_id: WRITABLE_DB_ID,
        }),
      ],
    });
    const state = createMockState({
      currentUser: USER,
      settings: mockSettings({
        "transforms-enabled": true,
        "token-features": createMockTokenFeatures({
          "transforms-basic": true,
        }),
      }),
    });
    setupEnterprisePlugins();
    renderWithProviders(<CreateTransformMenu />, {
      withRouter: true,
      storeInitialState: state,
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Create a transform" }),
    );
    await userEvent.click(await screen.findByText("Copy of a saved question"));

    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Our analytics"));

    expect(
      await within(modal).findByRole("link", { name: /Test question/ }),
    ).toHaveAttribute("data-disabled", "true");
    expect(
      within(modal).getByRole("link", { name: /Test model/ }),
    ).toHaveAttribute("data-disabled", "true");
    expect(
      within(modal).getByRole("link", { name: /Writable question/ }),
    ).not.toHaveAttribute("data-disabled");
  });
});
