import userEvent from "@testing-library/user-event";

import { setupEnterpriseTest } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  type CollectionEndpoints,
  findRequests,
  setupAuditInfoEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupCustomVizPluginListEndpoint,
  setupDashboardEndpoints,
  setupDatabasesEndpoints,
  setupLibraryEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUnauthorizedCollectionEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import type { SaveQuestionProps } from "metabase/common/components/SaveQuestionForm/types";
import { SaveQuestionModal } from "metabase/common/components/SaveQuestionModal";
import { QUESTION_NAME_MAX_LENGTH } from "metabase/common/utils/card";
import { createPreExistingRequiredFilterQuestion } from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  BaseEntityId,
  CollectionId,
  CollectionItem,
  DashboardId,
  RecentCollectionItem,
  RecentItem,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockDashboard,
  createMockDashboardTab,
  createMockRecentCollectionItem,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
});

const BOBBY_TEST_COLLECTION = createMockCollection({
  archived: false,
  can_write: true,
  description: null,
  id: 1,
  location: "/",
  name: "Bobby Tables's Personal Collection",
  personal_owner_id: 100,
});

const ROOT_TEST_COLLECTION = createMockCollection({
  ...ROOT_COLLECTION,
  can_write: false,
  effective_ancestors: [],
  id: "root",
});

const FOO_DASH_ID = 1;

const FOO_DASH = createMockDashboard({
  id: FOO_DASH_ID,
  collection_id: 1,
  name: "Foo Dashboard",
  tabs: [
    createMockDashboardTab({ id: 1, name: "Foo Tab 1" }),
    createMockDashboardTab({ id: 2, name: "Foo Tab 2" }),
  ],
});

const BAR_DASH = createMockDashboard({
  id: 2,
  collection_id: 1,
  name: "Bar Dashboard",
  tabs: [],
});

const TEST_COLLECTIONS = [ROOT_TEST_COLLECTION, BOBBY_TEST_COLLECTION];

const setup = async (
  question: Question,
  originalQuestion: Question | null = null,
  {
    collectionEndpoints,
    createError,
    personalCollectionItems = [],
    recentSelections = [],
    pickerRecentItems = [],
    hasRootCollectionAccess = true,
  }: {
    collectionEndpoints?: CollectionEndpoints;
    /** Without access, the API answers 403 for the root collection */
    hasRootCollectionAccess?: boolean;
    createError?: unknown;
    personalCollectionItems?: CollectionItem[];
    recentSelections?: RecentItem[];
    /** Recent views and selections listed in the save location picker */
    pickerRecentItems?: RecentItem[];
  } = {},
) => {
  const onCreateMock = jest.fn<
    ReturnType<SaveQuestionProps["onCreate"]>,
    Parameters<SaveQuestionProps["onCreate"]>
  >((question) =>
    createError === undefined
      ? Promise.resolve(question)
      : Promise.reject(createError),
  );
  const onSaveMock = jest.fn(() => Promise.resolve());
  const onCloseMock = jest.fn();

  if (!hasRootCollectionAccess) {
    setupUnauthorizedCollectionEndpoints(ROOT_TEST_COLLECTION);
  }

  if (collectionEndpoints) {
    setupCollectionByIdEndpoint({
      collections: collectionEndpoints.collections,
    });
    setupCollectionsEndpoints(collectionEndpoints);
  } else {
    setupCollectionByIdEndpoint({ collections: [BOBBY_TEST_COLLECTION] });
    setupCollectionsEndpoints({
      collections: TEST_COLLECTIONS,
      rootCollection: ROOT_TEST_COLLECTION,
    });
  }

  setupCollectionItemsEndpoint({
    collection: BOBBY_TEST_COLLECTION,
    collectionItems: personalCollectionItems,
  });
  setupDashboardEndpoints(FOO_DASH);
  setupDashboardEndpoints(BAR_DASH);
  setupLibraryEndpoints();
  setupDatabasesEndpoints([]);
  setupCustomVizPluginListEndpoint();

  setupRecentViewsAndSelectionsEndpoints(recentSelections, ["selections"]);
  setupRecentViewsAndSelectionsEndpoints(
    pickerRecentItems,
    ["selections", "views"],
    {},
    false,
  );

  const settings = mockSettings();

  const state = createMockState({
    settings,
    qb: createMockQueryBuilderState({
      card: question.card(),
      originalCard: originalQuestion?.card(),
    }),
  });
  const { rerender: _rerender } = renderWithProviders(
    <SaveQuestionModal
      question={question}
      originalQuestion={originalQuestion}
      onCreate={onCreateMock}
      onSave={onSaveMock}
      onClose={onCloseMock}
      opened={true}
    />,
    {
      storeInitialState: state,
    },
  );
  await screen.findByRole("button", { name: "Save" });

  const rerender = (nextQuestion: Question = question) => {
    _rerender(
      <SaveQuestionModal
        question={nextQuestion}
        originalQuestion={originalQuestion}
        onCreate={onCreateMock}
        onSave={onSaveMock}
        onClose={onCloseMock}
        opened={true}
      />,
    );
  };

  return { onSaveMock, onCreateMock, onCloseMock, rerender };
};

const EXPECTED_SUGGESTED_NAME = "Orders, Count";

function getQuestion({
  isSaved,
  name = "Q1",
  description = "Example",
  collection_id = null,
  dashboard_id = null,
  can_write = true,
  creationType,
}: {
  isSaved?: boolean;
  name?: string;
  description?: string;
  collection_id?: CollectionId | null;
  dashboard_id?: DashboardId | null;
  can_write?: boolean;
  creationType?: string;
} = {}) {
  const extraCardParams: Record<string, any> = { creationType };

  if (isSaved) {
    extraCardParams.id = 1; // if a card has an id, it means it's saved
    extraCardParams.name = name;
    extraCardParams.description = description;
    extraCardParams.collection_id = collection_id;
    extraCardParams.dashboard_id = dashboard_id;
    extraCardParams.can_write = can_write;
  }

  return new Question(
    {
      ...extraCardParams,
      display: "table",
      visualization_settings: {},
      type: "question",
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
          },
        ],
      }),
    },
    metadata,
  );
}

function getDirtyQuestion(originalQuestion: Question) {
  return originalQuestion
    .setQuery(Lib.limit(originalQuestion.query(), -1, 1))
    .markDirty();
}

async function fillForm({
  name,
  description,
}: {
  name?: string;
  description?: string;
}) {
  if (name) {
    const input = screen.getByLabelText("Name");
    await userEvent.clear(input);
    await userEvent.type(input, name);
  }
  if (description) {
    const input = screen.getByLabelText("Description");
    await userEvent.clear(input);
    await userEvent.type(input, description);
  }
}

const saveLocDropdown = () =>
  screen.getByLabelText(/Where do you want to save this/);

describe("SaveQuestionModal", () => {
  beforeAll(() => {
    console.error = jest.fn();
    console.warn = jest.fn();
  });

  describe("new question", () => {
    it("should suggest a name for structured queries and pressing enter should submit the form", async () => {
      const { onCreateMock } = await setup(getQuestion());
      expect(screen.getByLabelText("Name")).toHaveValue(
        EXPECTED_SUGGESTED_NAME,
      );
      expect(await screen.findByRole("button", { name: "Save" })).toHaveFocus();
      await userEvent.keyboard("{Enter}");
      expect(onCreateMock).toHaveBeenCalled();
    });

    it("should not suggest a name for native queries", async () => {
      await setup(
        new Question(
          {
            dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
              query: "select * from orders",
            }),
          },
          metadata,
        ),
      );

      expect(screen.getByLabelText("Name")).toHaveValue("");
    });

    it("should display empty description input", async () => {
      await setup(getQuestion());
      expect(screen.getByLabelText("Description")).toHaveValue("");
    });

    it("should call onCreate correctly with default form values", async () => {
      const question = getQuestion();
      const { onCreateMock } = await setup(question);

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).toHaveBeenCalledTimes(1);
      });

      const call = onCreateMock.mock.calls[0];
      expect(call.length).toBe(2);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBeUndefined();
      expect(newQuestion.displayName()).toBe(EXPECTED_SUGGESTED_NAME);
      expect(newQuestion.description()).toBe(null);
      expect(newQuestion.collectionId()).toBe(1);
    });

    it("should save into the personal collection, not a recently selected dashboard the user cannot write to", async () => {
      const { onCreateMock } = await setup(getQuestion(), null, {
        recentSelections: [
          createMockRecentCollectionItem({
            model: "dashboard",
            id: FOO_DASH_ID,
            name: FOO_DASH.name,
            can_write: false,
            parent_collection: { id: null, name: "Our analytics" },
          }),
        ],
      });

      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(BOBBY_TEST_COLLECTION.name),
      );
      expect(screen.queryByText(FOO_DASH.name)).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => expect(onCreateMock).toHaveBeenCalledTimes(1));
      const [newQuestion] = onCreateMock.mock.calls[0];
      expect(newQuestion.collectionId()).toBe(BOBBY_TEST_COLLECTION.id);
      expect(newQuestion.dashboardId()).toBeUndefined();
    });

    it("should call onCreate correctly with edited form", async () => {
      const question = getQuestion();
      const { onCreateMock } = await setup(question);

      await fillForm({
        name: "My favorite orders",
        description: "So many of them",
      });
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).toHaveBeenCalledTimes(1);
      });

      const call = onCreateMock.mock.calls[0];
      expect(call.length).toBe(2);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBeUndefined();
      expect(newQuestion.displayName()).toBe("My favorite orders");
      expect(newQuestion.description()).toBe("So many of them");
      expect(newQuestion.collectionId()).toBe(1);
    });

    it("should keep the edited name when the saved question replaces the question (metabase#55631)", async () => {
      const otherCollection = createMockCollection({
        id: 2,
        name: "Other collection",
      });
      const question = getQuestion();
      const { rerender } = await setup(question, null, {
        collectionEndpoints: {
          collections: [BOBBY_TEST_COLLECTION, otherCollection],
          rootCollection: ROOT_TEST_COLLECTION,
        },
      });
      expect(screen.getByLabelText("Name")).toHaveValue(
        EXPECTED_SUGGESTED_NAME,
      );
      await fillForm({ name: "Custom" });
      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(BOBBY_TEST_COLLECTION.name),
      );

      rerender(
        new Question(
          {
            ...question.card(),
            id: 10,
            name: "Custom",
            collection_id: otherCollection.id,
          },
          metadata,
        ),
      );

      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(otherCollection.name),
      );
      expect(screen.getByLabelText("Name")).toHaveValue("Custom");
    });

    it("should not allow to enter a name with more than 254 characters", async () => {
      const question = getQuestion();
      await setup(question);

      const nameInput = screen.getByLabelText("Name");
      const descriptionInput = screen.getByLabelText("Description");
      await userEvent.clear(nameInput);
      await userEvent.paste("A".repeat(255));
      await userEvent.click(descriptionInput);

      expect(
        await screen.findByText(/must be 254 characters or less/),
      ).toBeInTheDocument();
      expect(
        await screen.findByRole("button", { name: "Save" }),
      ).toBeDisabled();
    });

    it("should trim name and description", async () => {
      const question = getQuestion();
      const { onCreateMock } = await setup(question);

      await fillForm({
        name: "    My favorite orders ",
        description: "  So many of them   ",
      });
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).toHaveBeenCalledTimes(1);
      });

      const call = onCreateMock.mock.calls[0];
      expect(call.length).toBe(2);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBeUndefined();
      expect(newQuestion.displayName()).toBe("My favorite orders");
      expect(newQuestion.description()).toBe("So many of them");
      expect(newQuestion.collectionId()).toBe(1);
    });

    it('should correctly handle saving a question in the "root" collection', async () => {
      const question = getQuestion({
        collection_id: "root",
      });
      const { onCreateMock } = await setup(question);

      await fillForm({ name: "foo", description: "bar" });
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).toHaveBeenCalledTimes(1);
      });

      const call = onCreateMock.mock.calls[0];
      expect(call.length).toBe(2);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBeUndefined();
      expect(newQuestion.displayName()).toBe("foo");
      expect(newQuestion.description()).toBe("bar");
      expect(newQuestion.collectionId()).toBe(1);
    });

    it("should offer to save to 'Our analytics' if the user has curate access to it", async () => {
      const rootCollection = { ...ROOT_TEST_COLLECTION, can_write: true };
      const { onCreateMock } = await setup(getQuestion(), null, {
        collectionEndpoints: {
          collections: [rootCollection, BOBBY_TEST_COLLECTION],
          rootCollection,
        },
      });

      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent("Our analytics"),
      );
      expect(saveLocDropdown()).not.toHaveTextContent(
        BOBBY_TEST_COLLECTION.name,
      );

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(onCreateMock).toHaveBeenCalledTimes(1));
      expect(onCreateMock.mock.calls[0][0].collectionId()).toBeNull();
    });

    it("shouldn't call onSave when form is submitted", async () => {
      const question = getQuestion();
      const { onSaveMock } = await setup(question);

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      expect(onSaveMock).not.toHaveBeenCalled();
    });

    it("shouldn't show a control to overwrite a saved question", async () => {
      await setup(getQuestion());
      expect(
        screen.queryByText("Save as new question"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByText(/Replace original question, ".*"/),
      ).not.toBeInTheDocument();
    });
  });

  describe("saving as a new question", () => {
    it("should offer to replace the original question by default", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      await setup(getDirtyQuestion(originalQuestion), originalQuestion);

      expect(
        screen.getByLabelText(/Replace original question, ".*"/),
      ).toBeChecked();
      expect(screen.getByText("Save as new question")).not.toBeChecked();
    });

    it("should switch to the new question form", async () => {
      const CARD = {
        name: "Q1",
        description: "Example description",
        collection_id: null,
      };
      const originalQuestion = getQuestion({ isSaved: true, ...CARD });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));

      expect(screen.getByLabelText("Name")).toHaveValue(
        `${CARD.name} - Modified`,
      );
      expect(screen.getByLabelText("Description")).toHaveValue(
        CARD.description,
      );
      expect(screen.getByText("Our analytics")).toBeInTheDocument();
    });

    it("should allow to save a question with default form values", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      const { onCreateMock } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).toHaveBeenCalledTimes(1);
      });

      const call = onCreateMock.mock.calls[0];
      expect(call.length).toBe(2);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBeUndefined();
      expect(newQuestion.displayName()).toBe(
        `${originalQuestion.displayName()} - Modified`,
      );
      expect(newQuestion.description()).toBe("Example");
      expect(newQuestion.collectionId()).toBe(null);
    });

    it("show allow to save a question with an edited form", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      const { onCreateMock } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      await fillForm({ name: "My Q", description: "Sample" });
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).toHaveBeenCalledTimes(1);
      });

      const call = onCreateMock.mock.calls[0];
      expect(call.length).toBe(2);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBeUndefined();
      expect(newQuestion.displayName()).toBe("My Q");
      expect(newQuestion.description()).toBe("Sample");
      expect(newQuestion.collectionId()).toBe(null);
    });

    it("shouldn't allow to save a question if form is invalid", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      await setup(getDirtyQuestion(originalQuestion), originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      await userEvent.clear(screen.getByLabelText("Name"));
      await userEvent.clear(screen.getByLabelText("Description"));

      await waitFor(() => {
        expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      });
    });

    it("should show humanized validation message for saving a native query question", async () => {
      await setup(
        new Question(
          {
            dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
              query: "select * from orders",
            }),
          },
          metadata,
        ),
      );

      const inputEl = screen.getByLabelText("Name");
      await userEvent.click(inputEl);
      await userEvent.tab();

      const alertEl = screen.getByRole("alert");

      expect(inputEl).toHaveAttribute("aria-invalid", "true");
      expect(inputEl).toHaveAttribute("aria-describedby", alertEl.id);
      expect(alertEl).toHaveTextContent("required");
    });

    it("should show the server error message when saving fails (metabase#21597)", async () => {
      const message =
        'Invalid Field Filter: Field 164574 "PRODUCTS"."CATEGORY" belongs to Database 2276 "sample-dataset", but the query is against Database 2275 "test-data"';
      const { onCreateMock, onCloseMock } = await setup(
        new Question(
          {
            dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
              query: "SELECT 1",
            }),
            display: "table",
          },
          metadata,
        ),
        null,
        { createError: { status: 400, data: { message } } },
      );

      await userEvent.type(screen.getByLabelText("Name"), "The question name");
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      expect(onCreateMock).toHaveBeenCalledTimes(1);
      expect(await screen.findByText(message)).toBeInTheDocument();
      expect(onCloseMock).not.toHaveBeenCalled();
    });

    it("should show humanized validation message for saving a structured query question", async () => {
      await setup(getQuestion());

      const inputEl = screen.getByLabelText("Name");
      await userEvent.click(inputEl);
      await userEvent.clear(inputEl); // remove autogenerated name
      await userEvent.tab();

      const alertEl = screen.getByRole("alert");

      expect(inputEl).toHaveAttribute("aria-invalid", "true");
      expect(inputEl).toHaveAttribute("aria-describedby", alertEl.id);
      expect(alertEl).toHaveTextContent("required");
    });

    it("should not show collection input if saving directly from a dashboard", async () => {
      await setup(
        getQuestion({
          isSaved: true,
          collection_id: FOO_DASH.collection_id,
          dashboard_id: FOO_DASH.id, // <- question already has a dashboard save location
          creationType: "custom_question",
        }),
      );

      // value loads async here where it would already be in memory as the user is navigating
      // through the application so we have to wait for it to unmount from the DOM
      await waitFor(() => {
        expect(
          screen.queryByLabelText(/Where do you want to save this/),
        ).not.toBeInTheDocument();
      });
    });

    it("should show collection input if modifying a dashboard question", async () => {
      await setup(
        getQuestion({
          isSaved: true,
          collection_id: FOO_DASH.collection_id,
          dashboard_id: FOO_DASH.id, // <- question already has a dashboard save location
        }),
      );

      expect(
        screen.getByLabelText(/Where do you want to save this/),
      ).toBeInTheDocument();
    });

    it("should show tab input w/ default value if select dashboard has tabs", async () => {
      await setup(
        getQuestion({
          isSaved: true,
          collection_id: FOO_DASH.collection_id,
          dashboard_id: FOO_DASH.id, // <- question already has a dashboard save location
        }),
      );
      expect(
        await screen.findByLabelText(/Which tab should this go on/),
      ).toBeInTheDocument();
      await waitFor(() => {
        expect(
          screen.getByLabelText(/Which tab should this go on/),
        ).toHaveValue("Foo Tab 1");
      });
    });

    it("should show a picked dashboard as the save location and record it as a recent selection", async () => {
      mockGetBoundingClientRect();
      await setup(getQuestion(), null, {
        personalCollectionItems: [
          createMockCollectionItem({
            id: FOO_DASH_ID,
            model: "dashboard",
            name: FOO_DASH.name,
            collection_id: BOBBY_TEST_COLLECTION.id,
            can_write: true,
          }),
        ],
      });

      await userEvent.click(saveLocDropdown());
      await userEvent.click(
        await screen.findByRole("link", {
          name: new RegExp(BOBBY_TEST_COLLECTION.name),
        }),
      );
      await userEvent.click(await screen.findByText(FOO_DASH.name));
      await userEvent.click(
        await screen.findByRole("button", { name: "Select this dashboard" }),
      );

      await waitFor(() =>
        expect(
          screen.getByTestId("dashboard-and-collection-picker-button"),
        ).toHaveTextContent(FOO_DASH.name),
      );
      const recentSelections = await findRequests("POST");
      expect(recentSelections).toEqual([
        expect.objectContaining({
          url: expect.stringContaining("/api/activity/recents"),
          body: {
            context: "selection",
            model: "dashboard",
            model_id: FOO_DASH_ID,
          },
        }),
      ]);
    });

    it("should show a dashboard in a personal collection without sub-collections, next to the suggested dashboard", async () => {
      mockGetBoundingClientRect();
      const ROOT_DASH_ID = 3;
      const ROOT_DASH = createMockDashboard({
        id: ROOT_DASH_ID,
        collection_id: null,
        name: "Orders in a dashboard",
        tabs: [],
      });
      setupDashboardEndpoints(ROOT_DASH);
      const rootCollection = createMockCollection({
        ...ROOT_COLLECTION,
        can_write: true,
      });
      setupCollectionItemsEndpoint({
        collection: rootCollection,
        collectionItems: [
          createMockCollectionItem({
            id: ROOT_DASH_ID,
            model: "dashboard",
            name: ROOT_DASH.name,
            collection_id: null,
            can_write: true,
          }),
        ],
      });
      await setup(getQuestion(), null, {
        collectionEndpoints: {
          collections: [rootCollection, BOBBY_TEST_COLLECTION],
          rootCollection,
        },
        recentSelections: [
          createMockRecentCollectionItem({
            id: ROOT_DASH_ID,
            model: "dashboard",
            name: ROOT_DASH.name,
            can_write: true,
          }),
        ],
        personalCollectionItems: [
          createMockCollectionItem({
            id: FOO_DASH_ID,
            model: "dashboard",
            name: FOO_DASH.name,
            collection_id: BOBBY_TEST_COLLECTION.id,
            can_write: true,
          }),
        ],
      });

      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(ROOT_DASH.name),
      );
      await userEvent.click(saveLocDropdown());
      const personalCollectionLink = await screen.findByRole("link", {
        name: new RegExp(BOBBY_TEST_COLLECTION.name),
      });
      await waitFor(() =>
        expect(
          screen.getByRole("link", { name: new RegExp(ROOT_DASH.name) }),
        ).toHaveAttribute("data-active", "true"),
      );

      await userEvent.click(personalCollectionLink);
      await userEvent.click(await screen.findByText(FOO_DASH.name));
      await userEvent.click(
        await screen.findByRole("button", { name: "Select this dashboard" }),
      );

      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(FOO_DASH.name),
      );
    });

    it("should not list recent items the user cannot write to in the save location picker", async () => {
      mockGetBoundingClientRect();
      const recentItem = ({
        id,
        model,
        name,
        can_write,
      }: Pick<RecentCollectionItem, "id" | "name" | "can_write"> & {
        model: "collection" | "dashboard";
      }) =>
        createMockRecentCollectionItem({
          id,
          model,
          name,
          can_write,
          parent_collection: { id: null, name: "Our analytics" },
        });
      await setup(getQuestion(), null, {
        pickerRecentItems: [
          recentItem({
            id: 12,
            model: "collection",
            name: "Second collection",
            can_write: true,
          }),
          recentItem({
            id: 13,
            model: "collection",
            name: "Third collection",
            can_write: false,
          }),
          recentItem({
            id: 3,
            model: "dashboard",
            name: "Orders in a dashboard",
            can_write: true,
          }),
          recentItem({
            id: 4,
            model: "dashboard",
            name: "Third collection dashboard",
            can_write: false,
          }),
        ],
      });

      await userEvent.click(saveLocDropdown());
      const picker = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(picker).findByText("Recent items"));

      const recents = await within(picker).findByTestId("item-picker-level-1");
      expect(
        await within(recents).findByText("Second collection"),
      ).toBeInTheDocument();
      expect(
        within(recents).getByText("Orders in a dashboard"),
      ).toBeInTheDocument();
      expect(
        within(picker).queryByText("Third collection"),
      ).not.toBeInTheDocument();
      expect(
        within(picker).queryByText("Third collection dashboard"),
      ).not.toBeInTheDocument();
    });

    it("should now show tab input if selected dashboard has no tabs", async () => {
      await setup(
        getQuestion({
          isSaved: true,
          collection_id: BAR_DASH.collection_id,
          dashboard_id: BAR_DASH.id, // <- question already has a dashboard save location
        }),
      );
      await waitFor(() => {
        expect(
          screen.queryByLabelText(/Which tab should this go on/),
        ).not.toBeInTheDocument();
      });
    });
  });

  describe("overwriting a saved question", () => {
    it("should display original question's name on save mode control", async () => {
      const originalQuestion = getQuestion({
        isSaved: true,
        name: "Beautiful Orders",
      });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      await setup(dirtyQuestion, originalQuestion);

      expect(
        screen.getByText('Replace original question, "Beautiful Orders"'),
      ).toBeInTheDocument();
    });

    it("should call onSave correctly when form is submitted", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      const { onSaveMock } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onSaveMock).toHaveBeenCalledTimes(1);
      });

      const call: Question[] = onSaveMock.mock.calls[0];
      expect(call.length).toBe(1);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBe(originalQuestion.id());
      expect(newQuestion.displayName()).toBe(originalQuestion.displayName());
      expect(newQuestion.description()).toBe(originalQuestion.description());
      expect(newQuestion.collectionId()).toBe(originalQuestion.collectionId());
    });

    it("should allow switching to 'save as new' and back", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      const { onSaveMock } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      await userEvent.click(
        screen.getByText(/Replace original question, ".*"/),
      );
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onSaveMock).toHaveBeenCalledTimes(1);
      });

      const call: Question[] = onSaveMock.mock.calls[0];
      expect(call.length).toBe(1);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBe(originalQuestion.id());
      expect(newQuestion.displayName()).toBe(originalQuestion.displayName());
      expect(newQuestion.description()).toBe(originalQuestion.description());
      expect(newQuestion.collectionId()).toBe(originalQuestion.collectionId());
    });

    it("should preserve original question's collection id", async () => {
      const originalQuestion = getQuestion({
        isSaved: true,
        collection_id: 5,
      });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      const { onSaveMock } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onSaveMock).toHaveBeenCalledTimes(1);
      });

      const call: Question[] = onSaveMock.mock.calls[0];
      expect(call.length).toBe(1);

      const newQuestion = call[0];
      expect(newQuestion.id()).toBe(originalQuestion.id());
      expect(newQuestion.displayName()).toBe(originalQuestion.displayName());
      expect(newQuestion.description()).toBe(originalQuestion.description());
      expect(newQuestion.collectionId()).toBe(originalQuestion.collectionId());
    });

    it("shouldn't allow to save a question if form is invalid", async () => {
      await setup(getQuestion());

      await userEvent.clear(screen.getByLabelText("Name"));
      await userEvent.clear(screen.getByLabelText("Description"));

      await waitFor(() => {
        expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      });
    });

    it("shouldn't call onCreate when form is submitted", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      const { onCreateMock } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      await waitFor(() => {
        expect(onCreateMock).not.toHaveBeenCalled();
      });
    });

    it("should keep 'save as new' form values while switching saving modes", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      await setup(getDirtyQuestion(originalQuestion), originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      await fillForm({
        name: "Should not be erased",
        description: "This should not be erased too",
      });
      await userEvent.click(
        screen.getByText(/Replace original question, ".*"/),
      );
      await userEvent.click(screen.getByText("Save as new question"));

      await waitFor(() => {
        expect(screen.getByLabelText("Name")).toHaveValue(
          "Should not be erased",
        );
      });
      expect(screen.getByLabelText("Description")).toHaveValue(
        "This should not be erased too",
      );
    });

    it("should allow to replace a question with a long name (metabase#53042)", async () => {
      const originalQuestion = getQuestion({
        isSaved: true,
        name: "a".repeat(QUESTION_NAME_MAX_LENGTH),
      });
      await setup(getDirtyQuestion(originalQuestion), originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      const input = screen.getByLabelText("Name");

      expect(input).toHaveValue(`${originalQuestion.displayName()} - Modified`);
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(screen.getByText(/Replace original question/));

      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    });

    it("should allow to replace the question if new question form is invalid (metabase#13817)", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      await setup(getDirtyQuestion(originalQuestion), originalQuestion);

      await userEvent.click(screen.getByText("Save as new question"));
      await userEvent.clear(screen.getByLabelText("Name"));
      await userEvent.click(
        screen.getByText(/Replace original question, ".*"/),
      );

      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    });

    it("should not allow overwriting, nor saving to the original collection, when user does not have curate permission on it (metabase#20717, metabase#22727)", async () => {
      const originalQuestion = getQuestion({
        isSaved: true,
        name: "Beautiful Orders",
        can_write: false,
      });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);
      await setup(dirtyQuestion, originalQuestion);

      expect(
        screen.queryByText("Save as new question"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByText(/Replace original question, ".*"/),
      ).not.toBeInTheDocument();

      // The original question is in "Our analytics", where the user can only
      // view, so the new question goes to the personal collection (metabase#22727)
      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(BOBBY_TEST_COLLECTION.name),
      );
      expect(saveLocDropdown()).not.toHaveTextContent("Our analytics");
    });

    it("should not render empty content when render happens after question is saved (metabase#45416)", async () => {
      const originalQuestion = getQuestion({ isSaved: true });
      const dirtyQuestion = getDirtyQuestion(originalQuestion);

      const { rerender } = await setup(dirtyQuestion, originalQuestion);

      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      rerender();

      // verify that modal still has content
      expect(screen.getByText(/replace or save as new/i)).toBeInTheDocument();
    });
  });

  describe("without access to the root collection", () => {
    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("should not show the root collection name in the save location picker without access to it (metabase#23981)", async () => {
      mockGetBoundingClientRect();
      await setup(getQuestion(), null, { hasRootCollectionAccess: false });

      await waitFor(() =>
        expect(saveLocDropdown()).toHaveTextContent(BOBBY_TEST_COLLECTION.name),
      );
      await userEvent.click(saveLocDropdown());

      const picker = await screen.findByRole("dialog", {
        name: /Select a collection/,
      });
      await waitFor(() =>
        expect(within(picker).getByText("Collections")).toBeVisible(),
      );
      expect(
        within(picker).queryByText("Our analytics"),
      ).not.toBeInTheDocument();

      await userEvent.click(within(picker).getByText("Collections"));
      expect(
        within(picker).getByRole("button", { name: "Select this collection" }),
      ).toBeDisabled();
    });
  });

  it("should call onClose when Cancel button is clicked", async () => {
    const { onCloseMock } = await setup(getQuestion());
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));
    expect(onCloseMock).toHaveBeenCalledTimes(1);
  });

  it("should call onClose when close icon is clicked", async () => {
    const { onCloseMock } = await setup(getQuestion());
    await userEvent.click(screen.getByLabelText("Close"));
    expect(onCloseMock).toHaveBeenCalledTimes(1);
  });

  describe("Cache TTL field", () => {
    const question = Question.create({
      metadata,
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
          },
        ],
      }),
    });

    describe("OSS", () => {
      it("is not shown", async () => {
        await setup(question, null);
        expect(screen.queryByText("More options")).not.toBeInTheDocument();
        expect(
          screen.queryByText("Cache all question results for"),
        ).not.toBeInTheDocument();
      });
    });

    describe("EE", () => {
      beforeEach(() => {
        setupEnterpriseTest();
      });

      it("is not shown", async () => {
        await setup(question, null);
        expect(screen.queryByText("More options")).not.toBeInTheDocument();
        expect(
          screen.queryByText("Cache all question results for"),
        ).not.toBeInTheDocument();
      });
    });
  });

  describe("create new modals", () => {
    const newCollBtn = () =>
      screen.getByRole("button", {
        name: /new collection/i,
      });
    const newCollCancelButton = () =>
      within(screen.getByRole("dialog", { name: /new collection/ })).getByRole(
        "button",
        { name: /cancel/i },
      );
    const selectCollCancelButton = () =>
      within(
        screen.getByRole("dialog", { name: /Select a collection/ }),
      ).getByRole("button", { name: /cancel/i });
    const questionModalTitle = () =>
      screen.getByRole("heading", { name: /new question/i });

    const COLLECTION = {
      USER: BOBBY_TEST_COLLECTION,
      ROOT: createMockCollection({
        ...ROOT_COLLECTION,
        can_write: true,
      }),
      PARENT: createMockCollection({
        id: 2,
        name: "Parent collection",
        can_write: true,
      }),
      CHILD: createMockCollection({
        id: 3,
        name: "Child collection",
        can_write: true,
      }),
    };
    COLLECTION.CHILD.location = `/${COLLECTION.PARENT.id}/`;

    beforeEach(async () => {
      mockGetBoundingClientRect();

      setupCollectionItemsEndpoint({
        collection: COLLECTION.ROOT,
        collectionItems: [
          createMockCollectionItem({
            ...COLLECTION.PARENT,
            // Unjustified type cast. FIXME
            id: COLLECTION.PARENT.id as number,
            // Unjustified type cast. FIXME
            entity_id: COLLECTION.PARENT.entity_id as BaseEntityId,
            location: COLLECTION.PARENT.location || "/",
            type: undefined,
            model: "collection",
          }),
        ],
      });
      setupCollectionItemsEndpoint({
        collection: COLLECTION.PARENT,
        collectionItems: [
          createMockCollectionItem({
            ...COLLECTION.CHILD,
            // Unjustified type cast. FIXME
            id: COLLECTION.CHILD.id as number,
            // Unjustified type cast. FIXME
            entity_id: COLLECTION.CHILD.entity_id as BaseEntityId,
            location: COLLECTION.CHILD.location || "/",
            type: undefined,
            model: "collection",
          }),
        ],
      });
    });

    afterEach(() => {
      jest.restoreAllMocks();
    });

    describe("new collection modal", () => {
      it("should have a new collection button in the collection picker", async () => {
        await setup(getQuestion());
        await userEvent.click(saveLocDropdown());
        await waitFor(() => {
          expect(newCollBtn()).toBeInTheDocument();
        });
      });

      it("should open new collection modal and return to dashboard modal when clicking close", async () => {
        await setup(getQuestion());
        await userEvent.click(saveLocDropdown());
        await waitFor(() => expect(newCollBtn()).toBeInTheDocument());
        await userEvent.click(newCollBtn());
        await screen.findByText(/Give it a name/);
        await userEvent.click(newCollCancelButton());
        await userEvent.click(selectCollCancelButton());
        await waitFor(() => expect(questionModalTitle()).toBeInTheDocument());
      });

      it("should close the open dialogs one by one with the Escape key", async () => {
        const { onCloseMock } = await setup(getQuestion());
        await userEvent.click(saveLocDropdown());
        await waitFor(() => expect(newCollBtn()).toBeEnabled());
        await userEvent.click(newCollBtn());
        expect(
          await screen.findByRole("dialog", {
            name: "Create a new collection",
          }),
        ).toBeInTheDocument();

        await userEvent.keyboard("{Escape}");
        await waitFor(() =>
          expect(
            screen.queryByRole("dialog", { name: "Create a new collection" }),
          ).not.toBeInTheDocument(),
        );
        expect(
          screen.getByRole("dialog", { name: /Select a collection/ }),
        ).toBeInTheDocument();

        await userEvent.keyboard("{Escape}");
        await waitFor(() =>
          expect(
            screen.queryByRole("dialog", { name: /Select a collection/ }),
          ).not.toBeInTheDocument(),
        );
        expect(questionModalTitle()).toBeInTheDocument();
        expect(onCloseMock).not.toHaveBeenCalled();

        await userEvent.keyboard("{Escape}");
        await waitFor(() => expect(onCloseMock).toHaveBeenCalledTimes(1));
      });

      describe("new collection location", () => {
        beforeEach(async () => {
          await setup(getQuestion(), null, {
            collectionEndpoints: {
              collections: Object.values(COLLECTION),
              rootCollection: COLLECTION.ROOT,
            },
          });
        });

        it("should create collection inside nested folder", async () => {
          await userEvent.click(saveLocDropdown());
          await waitFor(() => expect(newCollBtn()).toBeInTheDocument());
          await userEvent.click(
            await screen.findByRole("link", {
              name: new RegExp(BOBBY_TEST_COLLECTION.name),
            }),
          );
          await userEvent.click(newCollBtn());
          await screen.findByText("Give it a name");
        });

        it("should create collection inside root folder", async () => {
          await userEvent.click(saveLocDropdown());
          await waitFor(() => expect(newCollBtn()).toBeInTheDocument());
          await userEvent.click(newCollBtn());
          await waitFor(() => {
            expect(
              screen.getByRole("heading", {
                name: "Create a new collection",
              }),
            ).toBeInTheDocument();
          });
        });
      });
    });
  });

  describe("required filter on pre-existing unfiltered question", () => {
    beforeEach(() => {
      setupAuditInfoEndpoint();
    });

    function createPreExistingUnfilteredQuestion({
      canWrite = true,
    }: { canWrite?: boolean } = {}) {
      const { tableQuery, originalQuestion, provider } =
        createPreExistingRequiredFilterQuestion({
          ordersOpts: { required_filter_default: null },
          card: {
            name: "Old Orders",
            description: "Created before required filter",
            collection_id: 1,
            can_write: canWrite,
            display: "table",
            visualization_settings: {},
            type: "question",
          },
        });
      return { baseQuery: tableQuery, originalQuestion, provider };
    }

    it("disables 'Save as new question' while keeping replace enabled when editing the query without the required filter", async () => {
      const { baseQuery, originalQuestion } =
        createPreExistingUnfilteredQuestion({ canWrite: true });
      const editedQuestion = originalQuestion
        .setQuery(Lib.limit(baseQuery, 0, 10))
        .markDirty();

      const { onSaveMock, onCreateMock } = await setup(
        editedQuestion,
        originalQuestion,
      );

      const replaceRadio = screen.getByRole("radio", {
        name: /Replace original question, "Old Orders"/,
      });
      const saveAsNewRadio = screen.getByRole("radio", {
        name: "Save as new question",
      });

      expect(replaceRadio).toBeChecked();
      expect(replaceRadio).toBeEnabled();
      expect(saveAsNewRadio).toBeDisabled();
      expect(saveAsNewRadio).toHaveAccessibleDescription(
        "Add a filter on Created At to save as a new question",
      );

      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(onSaveMock).toHaveBeenCalledTimes(1));
      expect(onCreateMock).not.toHaveBeenCalled();
    });

    it("keeps 'Save as new question' enabled when only display settings changed (query unchanged)", async () => {
      const { originalQuestion } = createPreExistingUnfilteredQuestion({
        canWrite: true,
      });
      const displayOnlyEdit = originalQuestion.setDisplay("bar").markDirty();

      const { onCreateMock } = await setup(displayOnlyEdit, originalQuestion);

      const saveAsNewRadio = screen.getByRole("radio", {
        name: "Save as new question",
      });
      expect(saveAsNewRadio).toBeEnabled();

      await userEvent.click(saveAsNewRadio);
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(onCreateMock).toHaveBeenCalledTimes(1));
    });

    it("enables 'Save as new question' once the edited query includes a filter on the required column", async () => {
      const { originalQuestion, provider } =
        createPreExistingUnfilteredQuestion({ canWrite: true });
      const filteredQuery = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [
              {
                type: "operator",
                operator: "not-null",
                args: [{ type: "column", name: "CREATED_AT" }],
              },
            ],
          },
        ],
      });
      const filteredQuestion = originalQuestion
        .setQuery(filteredQuery)
        .markDirty();

      const { onCreateMock } = await setup(filteredQuestion, originalQuestion);

      const saveAsNewRadio = screen.getByRole("radio", {
        name: "Save as new question",
      });
      expect(saveAsNewRadio).toBeEnabled();

      await userEvent.click(saveAsNewRadio);
      await userEvent.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(onCreateMock).toHaveBeenCalledTimes(1));
    });

    it("disables submit with an explanation in create-only mode when editing a read-only pre-existing unfiltered question", async () => {
      const { baseQuery, originalQuestion } =
        createPreExistingUnfilteredQuestion({ canWrite: false });
      const editedQuestion = originalQuestion
        .setQuery(Lib.limit(baseQuery, 0, 10))
        .markDirty();

      const { onCreateMock } = await setup(editedQuestion, originalQuestion);

      expect(
        screen.getByText(
          "Add a filter on Created At to save as a new question",
        ),
      ).toBeInTheDocument();

      const saveButton = screen.getByRole("button", { name: "Save" });
      expect(saveButton).toBeDisabled();

      await userEvent.click(saveButton);
      expect(onCreateMock).not.toHaveBeenCalled();
    });
  });
});
