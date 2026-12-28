import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupCardEndpoints,
  setupCardsByTypeEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
  setupListGraphNodeDependentsEndpoint,
  setupListSourceReplacementRunsEndpoint,
  setupListTransformTagsEndpoint,
  setupReplaceModelWithTransformEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { checkNotNull } from "metabase/utils/types";
import {
  createMockCard,
  createMockCollection,
  createMockDatabase,
  createMockRemoteSyncWorktree,
  createMockTable,
  createMockTokenFeatures,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { MigrateModelsPage } from "./MigrateModelsPage";

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
});

const SAMPLE_DATABASE = createMockDatabase({
  id: 1,
  name: "Sample Database",
  is_sample: true,
  features: ["transforms/table", "schemas"],
});
const WRITABLE_DATABASE = createMockDatabase({
  id: 2,
  name: "Writable Postgres12",
  features: ["transforms/table", "schemas"],
  tables: [createMockTable({ id: 20, db_id: 2, schema: "public" })],
});

const AUDIT_DATABASE = createMockDatabase({
  id: 3,
  name: "Internal Metabase Database",
  is_audit: true,
  features: ["transforms/table", "schemas"],
});

const SAMPLE_DB_MODEL = createMockCard({
  id: 101,
  name: "Sample DB model",
  type: "model",
  database_id: SAMPLE_DATABASE.id,
  collection: ROOT_COLLECTION,
});
const TARGET_MODEL = createMockCard({
  id: 102,
  name: "Target model",
  type: "model",
  database_id: WRITABLE_DATABASE.id,
  collection: ROOT_COLLECTION,
});

const READ_ONLY_MODEL = createMockCard({
  id: 104,
  name: "Read-only model",
  type: "model",
  database_id: WRITABLE_DATABASE.id,
  collection: ROOT_COLLECTION,
  can_write: false,
});

const ANALYTICS_MODEL = createMockCard({
  id: 103,
  name: "Analytics model",
  type: "model",
  database_id: AUDIT_DATABASE.id,
  collection: createMockCollection({
    id: 10,
    name: "Usage analytics",
    namespace: "analytics",
  }),
});

const PAGE_URL = Urls.transformMigrateModels();

type SetupOpts = {
  initialRoute?: string;
  canCreateTransforms?: boolean;
  isDefaultWorktree?: boolean;
  isRemoteSyncReadOnly?: boolean;
  areTransformsSynced?: boolean;
};

function setup({
  initialRoute = PAGE_URL,
  canCreateTransforms = true,
  isDefaultWorktree = true,
  isRemoteSyncReadOnly = false,
  areTransformsSynced = false,
}: SetupOpts = {}) {
  setupCardsByTypeEndpoint("model", [
    SAMPLE_DB_MODEL,
    TARGET_MODEL,
    READ_ONLY_MODEL,
    ANALYTICS_MODEL,
  ]);
  setupCardEndpoints(SAMPLE_DB_MODEL);
  setupCardEndpoints(TARGET_MODEL);
  setupCardEndpoints(READ_ONLY_MODEL);
  setupCardEndpoints(ANALYTICS_MODEL);
  setupDatabaseEndpoints(SAMPLE_DATABASE);
  setupDatabaseEndpoints(WRITABLE_DATABASE);
  setupDatabaseEndpoints(AUDIT_DATABASE);
  setupCollectionByIdEndpoint({ collections: [ROOT_COLLECTION] });
  setupListGraphNodeDependentsEndpoint([]);
  setupListSourceReplacementRunsEndpoint([]);
  setupListTransformTagsEndpoint([]);
  setupReplaceModelWithTransformEndpoint();

  const state = createMockState({
    currentUser: createMockUser({
      is_superuser: true,
      permissions: createMockUserPermissions({
        can_create_transforms: canCreateTransforms,
      }),
      worktree: createMockRemoteSyncWorktree({ is_default: isDefaultWorktree }),
    }),
    settings: mockSettings({
      "token-features": createMockTokenFeatures({ dependencies: true }),
      "git-sync-enabled": isRemoteSyncReadOnly,
      "git-sync-type": isRemoteSyncReadOnly ? "read-only" : "read-write",
      "git-sync-transforms": areTransformsSynced,
    }),
  });
  setupEnterprisePlugins();
  mockGetBoundingClientRect();

  const { router } = renderWithProviders(
    <Route path={PAGE_URL} element={<MigrateModelsPage />} />,
    {
      storeInitialState: state,
      withRouter: true,
      initialRoute,
    },
  );

  return { router: checkNotNull(router) };
}

async function selectModel(name: string) {
  await userEvent.click(
    await screen.findByRole("row", { name: new RegExp(name) }),
  );
  // the sidebar of the previous model stays until the new card loads
  await waitFor(() => {
    expect(
      within(screen.getByTestId("model-sidebar-header")).getByText(name),
    ).toBeInTheDocument();
  });
  return screen.getByTestId("model-sidebar");
}

describe("MigrateModelsPage", () => {
  it.each([
    {
      modelName: "Sample DB model",
      message: "Transforms can't be enabled on the Sample Database.",
    },
    {
      modelName: "Analytics model",
      message: "Transforms can't be enabled on the Usage Analytics database.",
    },
  ])(
    "disables the conversion of $modelName",
    async ({ modelName, message }) => {
      setup();

      expect(
        await screen.findByText("Pick a model to convert"),
      ).toBeInTheDocument();

      // positive control first: the button is also disabled while the list of
      // active replacement runs loads, so wait for it to be enabled
      const targetSidebar = await selectModel("Target model");
      await waitFor(() => {
        expect(
          within(targetSidebar).getByRole("button", {
            name: /Convert to a transform/,
          }),
        ).toBeEnabled();
      });

      // the runs have loaded, so only the database of the model can disable it now.
      // Until the database of the selected model loads, the sidebar still has
      // the database of the previous model, so wait for the settled state.
      await selectModel(modelName);
      await waitFor(() => {
        expect(
          within(screen.getByTestId("model-sidebar")).getByRole("button", {
            name: /Convert to a transform/,
          }),
        ).toBeDisabled();
      });

      await userEvent.hover(
        within(screen.getByTestId("model-sidebar")).getByRole("button", {
          name: /Convert to a transform/,
        }),
      );
      expect(await screen.findByRole("tooltip")).toHaveTextContent(message);
    },
  );

  it("disables the conversion in a worktree", async () => {
    setup({ isDefaultWorktree: false });

    const sidebar = await selectModel("Target model");
    const convertButton = await within(sidebar).findByRole("button", {
      name: /Convert to a transform/,
    });
    await userEvent.hover(convertButton);

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Models can't be converted to transforms in a worktree.",
    );
    expect(convertButton).toBeDisabled();
  });

  it.each([
    {
      name: "a model that can't be changed",
      modelName: "Read-only model",
      areTransformsSynced: false,
    },
    {
      name: "a model when transforms are synced",
      modelName: "Target model",
      areTransformsSynced: true,
    },
  ])(
    "disables the conversion of $name when remote sync is read-only",
    async ({ modelName, areTransformsSynced }) => {
      setup({ isRemoteSyncReadOnly: true, areTransformsSynced });

      const sidebar = await selectModel(modelName);
      const convertButton = await within(sidebar).findByRole("button", {
        name: /Convert to a transform/,
      });
      await userEvent.hover(convertButton);

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "This model can't be converted to a transform while synced content is read-only.",
      );
      expect(convertButton).toBeDisabled();
    },
  );

  it("allows the conversion of a model that can be changed when remote sync is read-only", async () => {
    setup({ isRemoteSyncReadOnly: true });

    const sidebar = await selectModel("Target model");

    // disabled until the list of active replacement runs loads
    await waitFor(() => {
      expect(
        within(sidebar).getByRole("button", { name: /Convert to a transform/ }),
      ).toBeEnabled();
    });
  });

  it("gives the worktree as the reason when remote sync is also read-only", async () => {
    setup({
      isDefaultWorktree: false,
      isRemoteSyncReadOnly: true,
      areTransformsSynced: true,
    });

    const sidebar = await selectModel("Target model");
    const convertButton = await within(sidebar).findByRole("button", {
      name: /Convert to a transform/,
    });
    await userEvent.hover(convertButton);

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Models can't be converted to transforms in a worktree.",
    );
    expect(convertButton).toBeDisabled();
  });

  it("disables the conversion without the permission to create transforms", async () => {
    setup({ canCreateTransforms: false });

    const sidebar = await selectModel("Target model");
    // the button is also disabled while the list of active replacement runs loads
    await waitForRequestsToSettle();

    expect(
      within(sidebar).getByRole("button", { name: /Convert to a transform/ }),
    ).toBeDisabled();
  });

  it("converts a model to a transform with the table name the user typed", async () => {
    setup();

    const sidebar = await selectModel("Target model");
    const convertButton = await within(sidebar).findByRole("button", {
      name: /Convert to a transform/,
    });
    // disabled until the list of active replacement runs loads
    await waitFor(() => expect(convertButton).toBeEnabled());
    await userEvent.click(convertButton);
    const modal = await screen.findByRole("dialog", {
      name: "Convert this model to a transform?",
    });

    const tableNameInput = await within(modal).findByLabelText("Table name");
    expect(tableNameInput).toHaveValue("target_model");

    await userEvent.clear(tableNameInput);
    await userEvent.type(tableNameInput, "mtt_output_table");
    await userEvent.click(
      within(modal).getByRole("button", { name: /Convert to a transform/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls(
          "path:/api/ee/replacement/replace-model-with-transform",
        ),
      ).toHaveLength(1);
    });
    const call = fetchMock.callHistory.lastCall(
      "path:/api/ee/replacement/replace-model-with-transform",
    );
    const body: unknown = JSON.parse(String(call?.options.body));
    expect(body).toEqual({
      card_id: TARGET_MODEL.id,
      transform_name: TARGET_MODEL.name,
      transform_target: {
        type: "table",
        name: "mtt_output_table",
        schema: "public",
        database: WRITABLE_DATABASE.id,
      },
      target_collection_id: null,
      transform_tag_ids: [],
    });
  });

  it("opens model in model-id URL parameter", async () => {
    setup({
      initialRoute: Urls.transformMigrateModels({ modelId: TARGET_MODEL.id }),
    });

    expect(
      await within(
        await screen.findByTestId("model-sidebar-header"),
      ).findByText("Target model"),
    ).toBeInTheDocument();
  });

  it("puts selected model in model-id URL parameter", async () => {
    const { router } = setup();

    await selectModel("Target model");
    expect(router.location.search).toBe(`?model-id=${TARGET_MODEL.id}`);

    await userEvent.click(
      within(screen.getByTestId("model-sidebar-header")).getByRole("button", {
        name: "Close",
      }),
    );
    expect(router.location.search).toBe("");
    expect(screen.queryByTestId("model-sidebar")).not.toBeInTheDocument();
  });

  it("opens other model when model-id URL parameter changes", async () => {
    const { router } = setup({
      initialRoute: Urls.transformMigrateModels({ modelId: TARGET_MODEL.id }),
    });
    expect(
      await within(
        await screen.findByTestId("model-sidebar-header"),
      ).findByText("Target model"),
    ).toBeInTheDocument();

    act(() =>
      router.navigate(
        Urls.transformMigrateModels({ modelId: SAMPLE_DB_MODEL.id }),
      ),
    );

    expect(
      await within(
        await screen.findByTestId("model-sidebar-header"),
      ).findByText("Sample DB model"),
    ).toBeInTheDocument();
  });

  it("does not open card that is not listed model", async () => {
    setup({ initialRoute: Urls.transformMigrateModels({ modelId: 999 }) });

    expect(
      await screen.findByRole("row", { name: /Target model/ }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("model-sidebar")).not.toBeInTheDocument();
    expect(fetchMock.callHistory.calls("path:/api/card/999")).toHaveLength(0);
  });
});
