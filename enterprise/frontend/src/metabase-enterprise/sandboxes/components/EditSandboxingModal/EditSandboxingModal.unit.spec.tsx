import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  DatabaseFeature,
  GroupTableAccessPolicy,
  GroupTableAccessPolicyWrite,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockGroup,
  createMockGroupTableAccessPolicy,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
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

const QUERY_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  source_question_id: TEST_CARD.id,
  dataset_query: TEST_CARD.dataset_query,
  conversion_state: "closed",
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", 13, null]],
  },
});

const ATTRIBUTE_ONLY_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  conversion_state: "closed",
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", 13, null]],
  },
});

interface SetupOpts {
  shouldMockQuestions?: boolean;
  policy?: GroupTableAccessPolicy;
  draft?: GroupTableAccessPolicyWrite;
  features?: DatabaseFeature[];
}

const setup = async ({
  shouldMockQuestions = false,
  policy = undefined,
  draft = undefined,
  features = COMMON_DATABASE_FEATURES,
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

  fetchMock.post("path:/api/mt/gtap/validate", 204);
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

  const onSave = jest.fn<void, [GroupTableAccessPolicyWrite]>();

  renderWithProviders(
    <EditSandboxingModal
      onCancel={jest.fn()}
      onSave={onSave}
      attributes={attributes}
      params={params}
      policy={policy}
      draft={draft}
    />,
  );

  await waitForLoaderToBeRemoved();

  return { onSave };
};

const pickTestCard = async () => {
  await screen.findByTestId("entity-picker-modal");
  await userEvent.click(
    await screen.findByRole("link", { name: /sandbox question/i }),
  );
  await userEvent.click(await screen.findByRole("button", { name: "Select" }));
};

const save = async () => {
  await userEvent.click(await screen.findByText("Save"));
  await waitFor(() => {
    expect(screen.queryByText("Saving...")).not.toBeInTheDocument();
  });
};

const getValidateBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/validate")
    .map((call): unknown => JSON.parse(String(call.options.body)));

describe("EditSandboxingModal", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  describe("creating new policy", () => {
    it("should save a column filter as an attribute-only sandbox", async () => {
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

      await save();

      expect(onSave).toHaveBeenCalledTimes(1);
      expect(onSave).toHaveBeenCalledWith({
        attribute_remappings: {
          foo: [
            "dimension",
            ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
            { "stage-number": 0 },
          ],
        },
        dataset_query: null,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
      expect(getValidateBodies()).toEqual([]);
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

      await save();

      expect(onSave).toHaveBeenCalledWith({
        attribute_remappings: {
          foo: [
            "dimension",
            ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
            { "stage-number": 0 },
          ],
        },
        dataset_query: null,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should copy the query of a picked question", async () => {
      const { onSave } = await setup({ shouldMockQuestions: true });

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(
        await screen.findByText(
          "Use a saved question to create a custom view for this table",
        ),
      );

      await userEvent.click(await screen.findByText("Select a question"));
      await pickTestCard();
      await save();

      expect(getValidateBodies()).toEqual([
        { table_id: PEOPLE_ID, source_question_id: TEST_CARD.id },
      ]);
      expect(onSave).toHaveBeenCalledTimes(1);
      expect(onSave).toHaveBeenCalledWith({
        attribute_remappings: {},
        source_question_id: TEST_CARD.id,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });
  });

  describe("editing policies", () => {
    it("should copy a picked question into an attribute-only sandbox", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: ATTRIBUTE_ONLY_POLICY,
      });

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(
        await screen.findByText(
          "Use a saved question to create a custom view for this table",
        ),
      );

      await userEvent.click(await screen.findByText("Select a question"));
      await pickTestCard();
      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
        source_question_id: TEST_CARD.id,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should show the source question of a sandbox query", async () => {
      await setup({ shouldMockQuestions: true, policy: QUERY_POLICY });

      expect(
        screen.getByRole("radio", {
          name: "Use a saved question to create a custom view for this table",
        }),
      ).toBeChecked();
      expect(screen.getByTestId("custom-view-picker-button")).toHaveTextContent(
        "sandbox question",
      );
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("should edit the mappings of a sandbox query whose source question is gone", async () => {
      const { onSave } = await setup({
        policy: createMockGroupTableAccessPolicy({
          ...QUERY_POLICY,
          source_question_id: null,
        }),
      });

      expect(screen.getByTestId("mapping-editor")).toBeInTheDocument();

      await userEvent.click(screen.getByLabelText("Remove mapping"));
      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {},
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should send neither policy form when only attribute mappings change", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
      });

      await userEvent.click(screen.getByLabelText("Remove mapping"));
      await save();

      expect(getValidateBodies()).toEqual([]);
      expect(onSave).toHaveBeenCalledTimes(1);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {},
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should send neither policy form when an attribute-only sandbox's mappings change", async () => {
      const { onSave } = await setup({
        policy: createMockGroupTableAccessPolicy({
          ...ATTRIBUTE_ONLY_POLICY,
          conversion_state: null,
          attribute_remappings: {
            foo: ["dimension", ["field", 13, null]],
            bar: ["dimension", ["field", 14, null]],
          },
        }),
      });

      await userEvent.click(screen.getAllByLabelText("Remove mapping")[1]);
      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should send the explicit empty query when switching to a column filter", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
      });

      await userEvent.click(
        screen.getByText("Filter by a column in the table"),
      );
      await save();

      expect(getValidateBodies()).toEqual([]);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
        dataset_query: null,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should copy the question again when it is picked again", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
      });

      await userEvent.click(screen.getByTestId("custom-view-picker-button"));
      await pickTestCard();
      await save();

      expect(getValidateBodies()).toEqual([
        { table_id: PEOPLE_ID, source_question_id: TEST_CARD.id },
      ]);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
        source_question_id: TEST_CARD.id,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should keep a pending copy when reopened from an unsaved draft", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: ATTRIBUTE_ONLY_POLICY,
        draft: {
          id: 1,
          table_id: PEOPLE_ID,
          group_id: 1,
          source_question_id: TEST_CARD.id,
          attribute_remappings: {},
        },
      });

      expect(screen.getByTestId("custom-view-picker-button")).toHaveTextContent(
        "sandbox question",
      );

      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {},
        source_question_id: TEST_CARD.id,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    describe("selected question menu", () => {
      it("should allow opening the selected question in a new tab", async () => {
        await setup({ shouldMockQuestions: true, policy: QUERY_POLICY });

        await userEvent.click(screen.getByLabelText("Question options"));

        const link = await screen.findByRole("menuitem", {
          name: /Go to question/,
        });
        expect(link).toHaveAttribute("href", "/question/1-sandbox-question");
        expect(link).toHaveAttribute("target", "_blank");
      });

      it("should allow choosing a different question from the menu", async () => {
        await setup({ shouldMockQuestions: true, policy: QUERY_POLICY });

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
        await setup({ shouldMockQuestions: true, policy: QUERY_POLICY });

        await userEvent.click(screen.getByTestId("custom-view-picker-button"));

        expect(
          await screen.findByTestId("entity-picker-modal"),
        ).toBeInTheDocument();
      });
    });
  });
});
