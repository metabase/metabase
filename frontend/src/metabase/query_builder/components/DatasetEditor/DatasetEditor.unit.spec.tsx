import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ComponentProps } from "react";

import { createMockMetadata } from "__support__/metadata";
import {
  setupCardQueryMetadataEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import {
  createMockQueryBuilderState,
  createMockQueryBuilderUIControlsState,
} from "__support__/state/qb";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { createRequiredFilterFixture } from "metabase/querying/required-filter/test-utils";
import type { DatasetEditorTab } from "metabase/redux/store";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Card,
  Database,
  Dataset,
  RawSeries,
  Table,
  UnsavedCard,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { DatasetEditor } from ".";

registerVisualizations();

const TEST_DB = createSampleDatabase();
const ROOT_COLLECTION = createMockCollection({ id: "root" });

const mockSavedCard = createMockCard({
  query_type: "native",
  dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
    query: "select * from orders",
  }),
});
const mockSavedModel: Card = { ...mockSavedCard, type: "model" };
const mockSavedListModel: Card = { ...mockSavedModel, display: "list" };
const mockSavedMetric = { ...mockSavedCard, type: "metric" };
const mockUnsavedCard = createMockUnsavedCard();

const noop = () => {};
const defaultDatasetEditorProps = {
  datasetEditorTab: "query",
  rawSeries: null,
  visualizationSettings: {},
  isDirty: false,
  isMetadataDirty: false,
  isRunning: true,
  isShowingDataReference: false,
  isShowingSnippetSidebar: false,
  isShowingTemplateTagsEditor: false,
  parameterValues: {},
  params: { slug: "query" },
  updateQuestion: noop,
  handleResize: noop,
  onCancelCreateNewModel: noop,
  cancelQuestionChanges: noop,
  onOpenModal: noop,
  onSave: noop,
  runQuestionQuery: noop,
  setMetadataDiff: noop,
  setQueryBuilderMode: noop,
  toggleDataReference: noop,
  toggleSnippetSidebar: noop,
  toggleTemplateTagsEditor: noop,
  runDirtyQuestionQuery: noop,
  dataReferenceStack: [],
  pushDataReferenceStack: noop,
  popDataReferenceStack: noop,
  setModalSnippet: noop,
  openSnippetModalWithSelectedText: noop,
  insertSnippet: noop,
  snippetCollectionId: null,
};

type SetupOpts = {
  card: Card | UnsavedCard;
  database?: Database;
  datasetEditorTab?: DatasetEditorTab;
  isDirty?: boolean;
  isRunning?: boolean;
  storeCard?: Card;
  result?: Dataset;
  updateQuestion?: ComponentProps<typeof DatasetEditor>["updateQuestion"];
};

const renderDatasetEditor = async ({
  card,
  database,
  datasetEditorTab = "query",
  isDirty = false,
  isRunning = true,
  storeCard,
  result,
  updateQuestion = noop,
}: SetupOpts) => {
  const effectiveDatabase = database ?? TEST_DB;
  setupDatabasesEndpoints([effectiveDatabase]);
  setupCollectionsEndpoints({ collections: [ROOT_COLLECTION] });
  setupNativeQuerySnippetEndpoints();
  setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
  setupUserMetabotPermissionsEndpoint();
  const question = new Question(
    card,
    database
      ? createMockMetadata({ databases: [database] })
      : createMockMetadata(),
  );

  fetchMock.get("path:/api/search", { body: { data: [] } });
  fetchMock.get("path:/api/model-index", { body: [] });

  const rawSeries: RawSeries | null = result ? [{ ...result, card }] : null;

  const { store } = renderWithProviders(
    <DatasetEditor
      {...defaultDatasetEditorProps}
      isDirty={isDirty}
      isRunning={isRunning}
      updateQuestion={updateQuestion}
      question={question}
      result={result}
      rawSeries={rawSeries}
    />,
    {
      storeInitialState: {
        ...(storeCard
          ? {
              entities: createMockEntitiesState({
                databases: [effectiveDatabase],
              }),
            }
          : {}),
        qb: createMockQueryBuilderState({
          ...(storeCard ? { card: storeCard } : {}),
          uiControls: createMockQueryBuilderUIControlsState({
            datasetEditorTab,
          }),
          queryResults: result ? [result] : null,
        }),
      },
    },
  );

  await screen.findByText("Query");

  return { store };
};

const failedResult = createMockDataset({
  data: createMockDatasetData({ cols: [] }),
  error: "column orders.note does not exist",
  status: "failed",
});

describe("DatasetEditor", () => {
  it("tries to load a model index for a saved model", async () => {
    await renderDatasetEditor({ card: mockSavedModel });
    const calls = fetchMock.callHistory.calls("path:/api/model-index");
    expect(calls).toHaveLength(1);
    expect(
      new URL(calls[0]?.request?.url ?? "").searchParams.get("model_id"),
    ).toBe(`${mockSavedModel.id}`);
  });

  it("does not try to load a model index for a saved question", async () => {
    await renderDatasetEditor({ card: mockSavedCard });
    const calls = fetchMock.callHistory.calls("path:/api/model-index");
    expect(calls).toHaveLength(0);
  });

  it("does not try to load a model index for a saved metric", async () => {
    await renderDatasetEditor({ card: mockSavedMetric });
    const calls = fetchMock.callHistory.calls("path:/api/model-index");
    expect(calls).toHaveLength(0);
  });

  it("does not try to load a model index when card is unsaved", async () => {
    await renderDatasetEditor({ card: mockUnsavedCard });
    const calls = fetchMock.callHistory.calls("path:/api/model-index");
    expect(calls).toHaveLength(0);
  });

  it("shows model settings when query fails (metabase#69928)", async () => {
    await renderDatasetEditor({
      card: mockSavedModel,
      datasetEditorTab: "metadata",
      result: failedResult,
    });
    expect(await screen.findByText("Model Settings")).toBeInTheDocument();
  });

  it.each([
    { name: "error message", result: failedResult },
    { name: "no error message", result: { ...failedResult, error: undefined } },
  ])(
    "keeps model settings when list view is chosen on failed query with $name",
    async ({ result }) => {
      setupCardQueryMetadataEndpoint(
        mockSavedModel,
        createMockCardQueryMetadata({ databases: [TEST_DB] }),
      );
      const { store } = await renderDatasetEditor({
        card: mockSavedModel,
        datasetEditorTab: "metadata",
        result,
      });
      await userEvent.click(await screen.findByText("List"));
      await waitFor(() =>
        expect(store.getState().qb.card?.display).toBe("list"),
      );
      expect(store.getState().qb.card?.visualization_settings).toEqual(
        mockSavedModel.visualization_settings,
      );
    },
  );

  it("does not show list layout panel when query fails", async () => {
    await renderDatasetEditor({
      card: mockSavedListModel,
      datasetEditorTab: "metadata",
      result: failedResult,
    });
    await userEvent.click(
      await screen.findByRole("button", { name: "Customize the List layout" }),
    );
    expect(
      await screen.findByText("Customize List layout"),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Customize List columns"),
    ).not.toBeInTheDocument();
    expect(
      screen.getByText("column orders.note does not exist"),
    ).toBeInTheDocument();
  });

  describe("required filter", () => {
    function createOrdersModelFixture({
      ordersOpts,
      applyDefaults,
    }: {
      ordersOpts?: Partial<Table>;
      applyDefaults: boolean;
    }) {
      const { database, tableQuery, defaultedQuery } =
        createRequiredFilterFixture(ordersOpts);
      const card = createMockCard({
        id: undefined,
        type: "model",
        dataset_query: Lib.toJsQuery(
          applyDefaults ? defaultedQuery : tableQuery,
        ),
      });
      return { database, card };
    }

    it("disables Save and explains why in a tooltip when a required filter is missing", async () => {
      const { database, card } = createOrdersModelFixture({
        ordersOpts: {
          required_filter_default: null,
          default_segment_id: null,
        },
        applyDefaults: false,
      });
      await renderDatasetEditor({
        card,
        storeCard: card,
        database,
        isDirty: true,
      });

      const saveButton = within(
        screen.getByTestId("dataset-edit-bar"),
      ).getByRole("button", { name: "Save" });
      expect(saveButton).toBeDisabled();

      await userEvent.hover(saveButton);
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Add a filter on Created At to save this model",
      );
    });

    it("enables Save with no required-filter tooltip once the required filter is satisfied", async () => {
      const { database, card } = createOrdersModelFixture({
        applyDefaults: true,
      });
      await renderDatasetEditor({
        card,
        storeCard: card,
        database,
        isDirty: true,
      });

      const saveButton = within(
        screen.getByTestId("dataset-edit-bar"),
      ).getByRole("button", { name: "Save" });
      expect(saveButton).toBeEnabled();

      await userEvent.hover(saveButton);
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });

    it("adds the required filter from the empty state column trigger", async () => {
      const { database, card } = createOrdersModelFixture({
        ordersOpts: {
          required_filter_default: null,
          default_segment_id: null,
        },
        applyDefaults: false,
      });
      const updateQuestion = jest.fn<void, [Question]>();
      await renderDatasetEditor({
        card,
        storeCard: card,
        database,
        isDirty: true,
        isRunning: false,
        updateQuestion,
      });

      const trigger = screen.getByRole("button", { name: "Created At" });
      expect(screen.getByText(/to run this model/)).toHaveTextContent(
        "Add a filter on Created At to run this model",
      );
      await userEvent.click(trigger);
      await userEvent.click(await screen.findByText("Today"));

      expect(updateQuestion).toHaveBeenCalledTimes(1);
      const [updatedQuestion] = updateQuestion.mock.calls[0];
      expect(Lib.requiredFilterViolation(updatedQuestion.query())).toBeNull();
      const [stageFilter] = Lib.filters(updatedQuestion.query(), 0);
      expect(
        Lib.displayInfo(updatedQuestion.query(), 0, stageFilter).displayName,
      ).toBe("Created At is today");
    });

    it("renders plain text with no trigger when the model cannot be edited", async () => {
      const { database, card: baseCard } = createOrdersModelFixture({
        ordersOpts: {
          required_filter_default: null,
          default_segment_id: null,
        },
        applyDefaults: false,
      });
      const card = { ...baseCard, archived: true };
      await renderDatasetEditor({
        card,
        storeCard: card,
        database,
        isDirty: true,
        isRunning: false,
      });

      expect(
        screen.getByText("Add a filter on Created At to run this model"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Created At" }),
      ).not.toBeInTheDocument();
    });
  });
});
