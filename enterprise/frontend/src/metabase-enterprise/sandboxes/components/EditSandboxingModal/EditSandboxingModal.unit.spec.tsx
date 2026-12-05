import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import _ from "underscore";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  findRequestBodies,
  setupAdhocQueryMetadataEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUserAttributesEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  DatabaseFeature,
  GroupTableAccessPolicy,
  ParameterTarget,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockGroup,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createPeopleIdField,
  createPeopleTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import EditSandboxingModal from "./EditSandboxingModal";

const attributes = ["foo", "bar"];
const params = {
  groupId: "1",
  tableId: String(PEOPLE_ID),
};

const EDITABLE_ROOT_COLLECTION = createMockCollection({
  ...ROOT_COLLECTION,
  can_write: true,
});

const TEST_CARD = createMockCard({
  id: 1,
  name: "sandbox question",
  can_write: true,
  collection_id: null,
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: PEOPLE_ID } }],
    }),
  ),
});

const SANDBOX_TYPE_ERROR =
  "Sandbox Questions can't return columns that have different types than the Table they are sandboxing.";

interface SetupOpts {
  shouldMockQuestions?: boolean;
  policy?: GroupTableAccessPolicy;
  features?: DatabaseFeature[];
  hasDifferentlyTypedCard?: boolean;
}

const setup = async ({
  shouldMockQuestions = false,
  policy = undefined,
  features = COMMON_DATABASE_FEATURES,
  hasDifferentlyTypedCard = false,
}: SetupOpts = {}) => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase({ features: features });

  setupDatabasesEndpoints([database]);
  setupCollectionsEndpoints({
    collections: [EDITABLE_ROOT_COLLECTION],
    rootCollection: EDITABLE_ROOT_COLLECTION,
  });

  setupRecentViewsAndSelectionsEndpoints([]);
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );

  fetchMock.post("path:/api/mt/gtap/validate", async (call) => {
    const body: unknown = await call.request?.json();
    const isTestCard =
      typeof body === "object" &&
      body !== null &&
      "card_id" in body &&
      body.card_id === TEST_CARD.id;
    // The backend rejects a card whose columns have other types than the
    // sandboxed table's (metabase#14612).
    return hasDifferentlyTypedCard && isTestCard
      ? { status: 400, body: { message: SANDBOX_TYPE_ERROR } }
      : 204;
  });
  fetchMock.get(
    "path:/api/permissions/group/1",
    createMockGroup({ members: [] }),
  );

  if (shouldMockQuestions) {
    fetchMock.get("path:/api/collection/root/items", {
      data: [{ id: TEST_CARD.id, name: TEST_CARD.name, model: "card" }],
    });
    fetchMock.get("path:/api/collection/1/items", {
      data: [],
    });
    fetchMock.get("path:/api/collection/1", EDITABLE_ROOT_COLLECTION);
    setupCardsEndpoints([TEST_CARD]);
    setupCardQueryMetadataEndpoint(
      TEST_CARD,
      createMockCardQueryMetadata({
        databases: [database],
      }),
    );
  }

  const onSave = jest.fn();

  renderWithProviders(
    <EditSandboxingModal
      onCancel={jest.fn()}
      onSave={onSave}
      attributes={attributes}
      params={params}
      policy={policy}
    />,
  );

  await waitForLoaderToBeRemoved();

  return { onSave };
};

const setupHiddenColumn = async ({
  policy,
}: { policy?: GroupTableAccessPolicy } = {}) => {
  mockGetBoundingClientRect();
  const peopleFields = createPeopleTable().fields ?? [];
  const database = createSampleDatabase({
    tables: [
      createPeopleTable({
        fields: peopleFields.filter((field) => field.id !== PEOPLE.ID),
      }),
    ],
  });
  const databaseWithHiddenColumn = createSampleDatabase({
    tables: [
      createPeopleTable({
        fields: peopleFields.map((field) =>
          field.id === PEOPLE.ID
            ? createPeopleIdField({ visibility_type: "sensitive" })
            : field,
        ),
      }),
    ],
  });

  setupDatabasesEndpoints([database]);
  fetchMock.post("path:/api/dataset/query_metadata", async (call) => {
    const body: unknown = await call.request?.json();
    const includesHiddenColumns =
      typeof body === "object" &&
      body !== null &&
      "settings" in body &&
      _.isEqual(body.settings, { include_sensitive_fields: true });
    return createMockCardQueryMetadata({
      databases: [includesHiddenColumns ? databaseWithHiddenColumn : database],
    });
  });
  fetchMock.get(
    "path:/api/permissions/group/1",
    createMockGroup({ name: "All Users", members: [] }),
  );

  renderWithProviders(
    <EditSandboxingModal
      onCancel={jest.fn()}
      onSave={jest.fn()}
      attributes={attributes}
      params={params}
      policy={policy}
    />,
  );
  await waitForLoaderToBeRemoved();
};

const DATA_GROUP_ID = 4;

interface SetupRouteOpts {
  target: ParameterTarget;
}

/**
 * Opens the policy of the data group on Products through the real modal route
 * the permissions editor navigates to, so the policy comes from the gtap
 * endpoint rather than from props.
 */
const setupRoute = async ({ target }: SetupRouteOpts) => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase();
  setupDatabasesEndpoints([database]);
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );
  setupUserAttributesEndpoint(["attr_uid", "attr_cat"]);
  fetchMock.get(
    `path:/api/permissions/group/${DATA_GROUP_ID}`,
    createMockGroup({ id: DATA_GROUP_ID, name: "data", members: [] }),
  );

  const policy: GroupTableAccessPolicy = {
    id: 7,
    group_id: DATA_GROUP_ID,
    table_id: PRODUCTS_ID,
    card_id: null,
    permission_id: null,
    attribute_remappings: { attr_cat: target },
  };
  fetchMock.get("path:/api/mt/gtap", (call) => {
    const params = new URL(call.url).searchParams;
    const isPolicyRequest =
      params.get("group_id") === String(DATA_GROUP_ID) &&
      params.get("table_id") === String(PRODUCTS_ID);
    return { status: 200, body: isPolicyRequest ? policy : null };
  });

  renderWithProviders(
    <Route
      path="/admin/permissions/data/database/:databaseId/schema/:schemaName/table/:tableId"
      element={<Outlet />}
    >
      {PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES}
    </Route>,
    {
      withRouter: true,
      initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}/schema/PUBLIC/table/${PRODUCTS_ID}/segmented/group/${DATA_GROUP_ID}`,
      storeInitialState: createMockState({
        settings: mockSettings({
          "token-features": createMockTokenFeatures({ sandboxes: true }),
        }),
      }),
    },
  );
};

describe("EditSandboxingModal", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  describe("EditSandboxingModal", () => {
    describe("creating new policy", () => {
      it("should allow creating a new policy", async () => {
        const { onSave } = await setup();

        expect(
          screen.getByText("Filter by a column in the table"),
        ).toBeInTheDocument();

        expect(
          await screen.findByText(
            "Use a saved question to create a custom view for this table",
          ),
        ).toBeInTheDocument();

        expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

        await userEvent.click(await screen.findByText("Pick a column"));
        await userEvent.click(await screen.findByText("ID"));

        await userEvent.click(
          screen.getByPlaceholderText("Pick a user attribute"),
        );
        await userEvent.click(await screen.findByText("foo"));

        await userEvent.click(screen.getByText("Save"));

        await waitFor(() =>
          expect(onSave).toHaveBeenCalledWith({
            attribute_remappings: {
              foo: [
                "dimension",
                ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
                { "stage-number": 0 },
              ],
            },
            card_id: null,
            group_id: 1,
            table_id: PEOPLE_ID,
          }),
        );
      });

      it("should not allow sandboxing with a question if that feature is not enabled", async () => {
        const { onSave } = await setup({ features: [] });

        expect(
          screen.queryByText("Filter by a column in the table"),
        ).not.toBeInTheDocument();

        expect(
          screen.queryByText(
            "Use a saved question to create a custom view for this table",
          ),
        ).not.toBeInTheDocument();

        expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

        await userEvent.click(await screen.findByText("Pick a column"));
        await userEvent.click(await screen.findByText("ID"));

        await userEvent.click(
          screen.getByPlaceholderText("Pick a user attribute"),
        );
        await userEvent.click(await screen.findByText("foo"));

        await userEvent.click(screen.getByText("Save"));

        await waitFor(() =>
          expect(onSave).toHaveBeenCalledWith({
            attribute_remappings: {
              foo: [
                "dimension",
                ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
                { "stage-number": 0 },
              ],
            },
            card_id: null,
            group_id: 1,
            table_id: PEOPLE_ID,
          }),
        );
      });

      it("should allow creating a new policy based on a card", async () => {
        const { onSave } = await setup({ shouldMockQuestions: true });

        expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

        await userEvent.click(
          await screen.findByText(
            "Use a saved question to create a custom view for this table",
          ),
        );

        await userEvent.click(await screen.findByText("Select a question"));
        await screen.findByTestId("entity-picker-modal");
        await userEvent.click(
          await screen.findByRole("link", { name: /sandbox question/i }),
        );
        await userEvent.click(
          await screen.findByRole("button", { name: "Select" }),
        );

        await userEvent.click(await screen.findByText("Save"));

        await waitFor(() => {
          expect(screen.queryByText("Saving...")).not.toBeInTheDocument();
        });

        await waitFor(() => {
          expect(onSave).toHaveBeenCalledWith({
            attribute_remappings: {},
            card_id: 1,
            group_id: 1,
            table_id: PEOPLE_ID,
          });
        });
      });

      it("should show the backend error when the card has differently-typed columns (metabase#14612)", async () => {
        const { onSave } = await setup({
          shouldMockQuestions: true,
          hasDifferentlyTypedCard: true,
        });

        await userEvent.click(
          await screen.findByText(
            "Use a saved question to create a custom view for this table",
          ),
        );
        await userEvent.click(await screen.findByText("Select a question"));
        await screen.findByTestId("entity-picker-modal");
        await userEvent.click(
          await screen.findByRole("link", { name: /sandbox question/i }),
        );
        await userEvent.click(
          await screen.findByRole("button", { name: "Select" }),
        );
        await userEvent.click(await screen.findByText("Save"));

        expect(await screen.findByText(SANDBOX_TYPE_ERROR)).toBeInTheDocument();
        expect(
          await findRequestBodies({
            method: "POST",
            urlSuffix: "/api/mt/gtap/validate",
          }),
        ).toEqual([
          {
            attribute_remappings: {},
            card_id: TEST_CARD.id,
            group_id: 1,
            table_id: PEOPLE_ID,
          },
        ]);
        expect(onSave).not.toHaveBeenCalled();
      });
    });
  });

  describe("editing policies", () => {
    it("should allow editing an existing policy", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: {
          id: 1,
          table_id: 1,
          group_id: 1,
          card_id: null,
          permission_id: 50,
          attribute_remappings: {
            foo: ["dimension", ["field", 13, null]],
          },
        },
      });

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(
        await screen.findByText(
          "Use a saved question to create a custom view for this table",
        ),
      );

      await userEvent.click(await screen.findByText("Select a question"));
      await screen.findByTestId("entity-picker-modal");
      await userEvent.click(
        await screen.findByRole("link", { name: /sandbox question/i }),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: "Select" }),
      );

      await userEvent.click(await screen.findByText("Save"));

      await waitFor(() => {
        expect(screen.queryByText("Saving...")).not.toBeInTheDocument();
      });

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
        permission_id: 50,
        card_id: 1,
        group_id: 1,
        table_id: 1,
      });
    });

    describe("selected question menu", () => {
      const policyWithCard: GroupTableAccessPolicy = {
        id: 1,
        table_id: 1,
        group_id: 1,
        card_id: TEST_CARD.id,
        permission_id: 50,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
      };

      it("should allow opening the selected question in a new tab", async () => {
        await setup({ shouldMockQuestions: true, policy: policyWithCard });

        await userEvent.click(screen.getByLabelText("Question options"));

        const link = await screen.findByRole("menuitem", {
          name: /Go to question/,
        });
        expect(link).toHaveAttribute("href", "/question/1-sandbox-question");
        expect(link).toHaveAttribute("target", "_blank");
      });

      it("should allow choosing a different question from the menu", async () => {
        await setup({ shouldMockQuestions: true, policy: policyWithCard });

        await userEvent.click(screen.getByLabelText("Question options"));
        await userEvent.click(
          await screen.findByRole("menuitem", {
            name: /Replace/,
          }),
        );

        expect(
          await screen.findByTestId("entity-picker-modal"),
        ).toBeInTheDocument();
      });

      it("should open the question picker when clicking the button outside the menu trigger", async () => {
        await setup({ shouldMockQuestions: true, policy: policyWithCard });

        await userEvent.click(screen.getByTestId("custom-view-picker-button"));

        expect(
          await screen.findByTestId("entity-picker-modal"),
        ).toBeInTheDocument();
      });
    });
  });
  describe("columns hidden from users (metabase#26385)", () => {
    it("should offer hidden column and name it in summary", async () => {
      await setupHiddenColumn();

      await userEvent.click(await screen.findByText("Pick a column"));
      await userEvent.click(await screen.findByText("ID"));
      await userEvent.click(
        screen.getByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(await screen.findByText("foo"));

      const summary = await screen.findByLabelText("Summary");
      expect(await within(summary).findByText("ID")).toBeInTheDocument();
    });

    it("should select hidden column of existing policy", async () => {
      await setupHiddenColumn({
        policy: {
          id: 1,
          table_id: PEOPLE_ID,
          group_id: 1,
          card_id: null,
          permission_id: 50,
          attribute_remappings: {
            foo: ["dimension", ["field", PEOPLE.ID, null]],
          },
        },
      });

      expect(
        await screen.findByRole("button", { name: "ID" }),
      ).toBeInTheDocument();
    });
  });

  describe("matching the target of an existing policy", () => {
    beforeAll(() => {
      mockSettings({
        "token-features": createMockTokenFeatures({ sandboxes: true }),
      });
      setupEnterpriseOnlyPlugin("sandboxes");
    });

    it.each<[string, ParameterTarget]>([
      [
        "without dimension or field ref options",
        ["dimension", ["field", PRODUCTS.CATEGORY, null]],
      ],
      [
        "with dimension options",
        [
          "dimension",
          ["field", PRODUCTS.CATEGORY, null],
          { "stage-number": 0 },
        ],
      ],
      [
        "with field ref options",
        [
          "dimension",
          ["field", PRODUCTS.CATEGORY, { "base-type": "type/Text" }],
          { "stage-number": 0 },
        ],
      ],
    ])("selects the column of a target %s", async (_name, target) => {
      await setupRoute({ target });

      const modal = await screen.findByRole("dialog", {
        name: "Configure row and column security for this table",
      });
      const columnButton = await within(modal).findByRole("button", {
        name: "Category",
      });
      expect(
        within(modal).getByText("attr_cat", { selector: "span" }),
      ).toBeInTheDocument();

      await userEvent.click(columnButton);
      expect(
        await within(modal).findByRole("option", { name: "Category" }),
      ).toHaveAttribute("aria-selected", "true");
      expect(
        within(modal).getByRole("option", { name: "Title" }),
      ).toHaveAttribute("aria-selected", "false");
    });
  });
});
