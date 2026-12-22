import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ComponentProps } from "react";
import _ from "underscore";

import { getEditor, getPillTexts } from "__support__/filter-bar";
import { renderWithRegisterActionsSpy } from "__support__/kbar";
import {
  createMockMetadata,
  createMockMetadataFromState,
} from "__support__/metadata";
import {
  setupListDatabaseSchemasEndpoint,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { setupGetUserKeyValueEndpoint } from "__support__/server-mocks/user-key-value";
import { createMockState } from "__support__/state";
import { createMockQueryBuilderState } from "__support__/state/qb";
import { createMockEntitiesState } from "__support__/store";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as Analytics from "metabase/analytics";
import {
  BEFORE_RULE,
  createRequiredFilterDatabase,
  createRequiredFilterFixture,
} from "metabase/querying/required-filter/test-utils";
import { Route } from "metabase/router";
import MetabaseSettings from "metabase/utils/settings";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Card,
  Database,
  DatabaseId,
  UnsavedCard,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { FormulaBarSlotProvider, useFormulaBarOwnership } from "../FormulaBar";

import { ViewTitleHeader } from "./ViewTitleHeader";

console.warn = jest.fn();
console.error = jest.fn();

const ORDERS_TABLE = createOrdersTable();
const PRODUCTS_TABLE = createProductsTable();
const HIDDEN_ORDERS_TABLE = createOrdersTable({
  data_layer: "hidden",
});

const ORDERS_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
);

const FILTERED_GUI_QUESTION: Partial<UnsavedCard> = {
  display: "table",
  visualization_settings: {},
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: "<",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 50 },
              ],
            },
            {
              type: "operator",
              operator: "not-null",
              args: [{ type: "column", name: "TAX" }],
            },
          ],
        },
      ],
    }),
  ),
};

const FILTERED_MULTI_STAGE_GUI_QUESTION: Partial<Card> = {
  display: "table",
  visualization_settings: {},
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "SUBTOTAL" },
                { type: "literal", value: 0 },
              ],
            },
          ],
          aggregations: [
            {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
            {
              name: "13857_CE",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "operator", operator: "count", args: [] },
                  { type: "literal", value: 1 },
                ],
              },
            },
          ],
          breakouts: [{ type: "column", name: "CREATED_AT", unit: "year" }],
        },
        {
          expressions: [
            {
              name: "Double the fun",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "sum" },
                  { type: "literal", value: 2 },
                ],
              },
            },
            {
              name: "13857_CC",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "13857_CE" },
                  { type: "literal", value: 1234 },
                ],
              },
            },
          ],
        },
      ],
    }),
  ),
};

const POST_AGGREGATION_FILTER_GUI_QUESTION: Partial<Card> = {
  display: "table",
  visualization_settings: {},
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: PEOPLE_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [
            { type: "column", name: "LATITUDE" },
            { type: "column", name: "LONGITUDE" },
          ],
        },
        {
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "count" },
                { type: "literal", value: 2 },
              ],
            },
          ],
        },
      ],
    }),
  ),
};

const SAVED_QUESTION = {
  id: 1,
  name: "Q1",
  description: null,
  collection_id: null,
  can_write: true,
};

function getAdHocQuestionCard(overrides?: Partial<UnsavedCard>): UnsavedCard {
  return createMockUnsavedCard({
    visualization_settings: {},
    dataset_query: ORDERS_QUERY,
    ...overrides,
  });
}

function createAdHocNativeCard(opts?: Partial<UnsavedCard>): UnsavedCard {
  return createMockUnsavedCard({
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from orders",
    }),
    ...opts,
  });
}

function createSavedNativeCard(opts?: Partial<Card>): Card {
  return createMockCard({
    query_type: "native",
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select * from orders",
    }),
    ...opts,
  });
}

function getNativeQuestionCard(): UnsavedCard {
  return createAdHocNativeCard();
}

function getNativeQuestionCardWithUnmappedTag(
  type: "dimension" | "temporal-unit",
): UnsavedCard {
  const query = Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
    query: "select * from products where {{my_filter}}",
    templateTags: {
      my_filter: {
        id: "24d574c5-40e7-4e9d-9d0e-3fbc7b1f7bd0",
        name: "my_filter",
        "display-name": "My Filter",
        type: "text",
      },
    },
  });
  return createAdHocNativeCard({
    dataset_query: Lib.toJsQuery(
      Lib.withTemplateTags(
        query,
        Lib.templateTags(query).map((tag) => ({ ...tag, type })),
      ),
    ),
  });
}

function getEmptyNativeQuestionCard({
  database,
}: {
  database: DatabaseId | null;
}): UnsavedCard {
  return createAdHocNativeCard({
    dataset_query: {
      ...Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, { query: "" }),
      database,
    },
  });
}

function getSavedGUIQuestionCard(overrides?: Partial<Card>): Card {
  return createMockCard({
    visualization_settings: {},
    dataset_query: ORDERS_QUERY,
    ...SAVED_QUESTION,
    ...overrides,
  });
}

function getSavedNativeQuestionCard(overrides?: Partial<Card>): Card {
  return createSavedNativeCard({ ...SAVED_QUESTION, ...overrides });
}

function mockSettings({ enableNestedQueries = true } = {}) {
  MetabaseSettings.get = jest.fn().mockImplementation((key: string) => {
    if (key === "enable-nested-queries") {
      return enableNestedQueries;
    }
    return false;
  });
}

type CancelQuery = ComponentProps<typeof ViewTitleHeader>["cancelQuery"];

interface SetupOpts extends Partial<ComponentProps<typeof ViewTitleHeader>> {
  card: Card | UnsavedCard;
  database?: Database | null;
  settings?: { enableNestedQueries?: boolean };
  hideOrdersTable?: boolean;
  storeCard?: Card;
  storeOriginalCard?: Card;
}

function buildSetup({
  card,
  database = createSampleDatabase(),
  settings,
  isActionListVisible = true,
  isAdditionalInfoVisible = true,
  isDirty = false,
  isRunnable = true,
  hideOrdersTable = false,
  storeCard,
  storeOriginalCard,
  ...props
}: SetupOpts) {
  mockSettings(settings);

  setupTableEndpoints(ORDERS_TABLE);
  setupTableEndpoints(PRODUCTS_TABLE);
  setupListDatabaseSchemasEndpoint(SAMPLE_DB_ID, ["PUBLIC"]);
  setupGetUserKeyValueEndpoint({
    namespace: "user_acknowledgement",
    key: "turn_into_model_modal",
    value: false,
  });

  const callbacks = {
    runQuestionQuery: jest.fn(),
    updateQuestion: jest.fn(),
    setQueryBuilderMode: jest.fn(),
    onOpenModal: jest.fn(),
    onAddFilter: jest.fn(),
    onCloseFilter: jest.fn(),
    editSummary: jest.fn(),
    onOpenQuestionInfo: jest.fn(),
    onCloseSummary: jest.fn(),
    onSave: jest.fn(),
  };

  const storeInitialState = createMockState({
    entities: createMockEntitiesState({
      databases: database ? [database] : [],
      questions: "id" in card ? [card] : [],
      tables: hideOrdersTable
        ? [PRODUCTS_TABLE, HIDDEN_ORDERS_TABLE]
        : undefined,
    }),
    ...(storeCard
      ? {
          qb: createMockQueryBuilderState({
            card: storeCard,
            originalCard: storeOriginalCard,
          }),
        }
      : {}),
  });

  const metadata = createMockMetadataFromState(storeInitialState);
  const question = new Question(card, metadata);

  const viewTitleHeaderProps: ComponentProps<typeof ViewTitleHeader> = {
    isNavBarOpen: false,
    isObjectDetail: false,
    isBookmarked: false,
    isSaved: false,
    isModelOrMetric: false,
    isNativeEditorOpen: false,
    isShowingSummarySidebar: false,
    isResultDirty: false,
    isShowingQuestionInfoSidebar: false,
    areFiltersExpanded: false,
    queryBuilderMode: "dataset",
    isRunning: false,
    toggleBookmark: jest.fn(),
    cancelQuery: jest.fn(),
    onExpandFilters: jest.fn(),
    onCollapseFilters: jest.fn(),
    onCloseQuestionInfo: jest.fn(),
    ...callbacks,
    ...props,
    question,
    isActionListVisible,
    isAdditionalInfoVisible,
    isDirty,
    isRunnable,
  };

  return { question, callbacks, storeInitialState, viewTitleHeaderProps };
}

function setup(opts: SetupOpts) {
  const { question, callbacks, storeInitialState, viewTitleHeaderProps } =
    buildSetup(opts);

  renderWithProviders(
    <Route path="/" element={<ViewTitleHeader {...viewTitleHeaderProps} />} />,
    {
      withRouter: true,
      storeInitialState,
    },
  );

  return { question, ...callbacks };
}

function setupWithKBar(opts: SetupOpts) {
  const { question, callbacks, storeInitialState, viewTitleHeaderProps } =
    buildSetup(opts);

  const { rerender, getRegistrationsOf } = renderWithRegisterActionsSpy(
    <ViewTitleHeader {...viewTitleHeaderProps} />,
    { withRouter: true, storeInitialState },
  );

  return {
    question,
    props: viewTitleHeaderProps,
    rerender,
    getRegistrationsOf,
    ...callbacks,
  };
}

function FormulaBarControls() {
  const { open, close } = useFormulaBarOwnership();
  return (
    <>
      <button onClick={open}>Open formula</button>
      <button onClick={close}>Close formula</button>
    </>
  );
}

function setupAdHoc(props: Partial<SetupOpts> = {}) {
  return setup({ card: getAdHocQuestionCard(), ...props });
}

function setupNative(props?: Partial<SetupOpts>) {
  return setup({ card: getNativeQuestionCard(), ...props });
}

function setupSavedNative(props: Partial<SetupOpts> = {}) {
  const collection = {
    id: "root",
    name: "Our analytics",
  };

  fetchMock.get("path:/api/collection/root", collection);

  const utils = setup({ card: getSavedNativeQuestionCard(), ...props });

  return {
    ...utils,
    collection,
  };
}

afterEach(() => {
  delete window.overrideIsWithinIframe;
});

describe("ViewTitleHeader", () => {
  const TEST_CASE = {
    SAVED_GUI_QUESTION: {
      card: getSavedGUIQuestionCard(),
      questionType: "saved GUI question",
    },
    AD_HOC_QUESTION: {
      card: getAdHocQuestionCard(),
      questionType: "ad-hoc GUI question",
    },
    NATIVE_QUESTION: {
      card: getNativeQuestionCard(),
      questionType: "not saved native question",
    },
    SAVED_NATIVE_QUESTION: {
      card: getSavedNativeQuestionCard(),
      questionType: "saved native question",
    },
  };

  const ALL_TEST_CASES = Object.values(TEST_CASE);
  const GUI_TEST_CASES = [
    TEST_CASE.SAVED_GUI_QUESTION,
    TEST_CASE.AD_HOC_QUESTION,
  ];
  const NATIVE_TEST_CASES = [
    TEST_CASE.SAVED_NATIVE_QUESTION,
    TEST_CASE.NATIVE_QUESTION,
  ];
  const SAVED_QUESTIONS_TEST_CASES = [
    TEST_CASE.SAVED_GUI_QUESTION,
    TEST_CASE.SAVED_NATIVE_QUESTION,
  ];

  describe("Common", () => {
    ALL_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("offers to save", () => {
          const { onOpenModal } = setup({ card, isDirty: true });
          fireEvent.click(screen.getByText("Save"));
          expect(onOpenModal).toHaveBeenCalledWith("save");
        });

        it("does not offer to save if it's not dirty", () => {
          setup({ card, isDirty: false });
          expect(screen.queryByText("Save")).not.toBeInTheDocument();
        });

        it("offers to refresh query results", () => {
          const { runQuestionQuery } = setup({ card });
          fireEvent.click(screen.getByLabelText("refresh icon"));
          expect(runQuestionQuery).toHaveBeenCalledWith({ ignoreCache: true });
        });

        it("does not offer to refresh query results if question is not runnable", () => {
          setup({ card, isRunnable: false });
          expect(
            screen.queryByLabelText("refresh icon"),
          ).not.toBeInTheDocument();
        });

        it("does not offer to modify a query when a user doesn't have data permissions", () => {
          setup({ card, database: null, queryBuilderMode: "view" });
          expect(
            screen.queryByTestId("filters-visibility-control"),
          ).not.toBeInTheDocument();
          expect(screen.queryByText("Summarize")).not.toBeInTheDocument();
          expect(
            screen.queryByTestId("notebook-button"),
          ).not.toBeInTheDocument();
          expect(screen.getByLabelText("refresh icon")).toBeInTheDocument();
        });

        it("displays refresh button tooltip for the refresh button", async () => {
          setup({ card });
          const refreshButton = screen.getByLabelText("refresh icon");
          await userEvent.hover(refreshButton);
          const tooltip = await screen.findByRole("tooltip");
          expect(tooltip).toHaveTextContent("Refresh");
        });
      });
    });
  });

  describe("GUI", () => {
    GUI_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("displays database and table names", async () => {
          setup({ card });

          expect(
            await screen.findByText("Sample Database"),
          ).toBeInTheDocument();
          expect(await screen.findByText("Orders")).toBeInTheDocument();
        });

        it("offers to filter query results", () => {
          setup({
            card,
            queryBuilderMode: "view",
          });
          expect(
            screen.getByTestId("filters-visibility-control"),
          ).toBeInTheDocument();
        });

        it("offers to summarize query results", () => {
          const { editSummary } = setup({
            card,
            queryBuilderMode: "view",
          });
          fireEvent.click(screen.getByText("Summarize"));
          expect(editSummary).toHaveBeenCalled();
        });

        it("allows to open notebook editor", () => {
          const { setQueryBuilderMode } = setup({
            card,
            queryBuilderMode: "view",
          });
          fireEvent.click(screen.getByTestId("notebook-button"));
          expect(setQueryBuilderMode).toHaveBeenCalledWith("notebook");
        });

        it("allows to close notebook editor", () => {
          const { setQueryBuilderMode } = setup({
            card,
            queryBuilderMode: "notebook",
            result: createMockDataset(),
          });
          fireEvent.click(screen.getByTestId("notebook-button"));
          expect(setQueryBuilderMode).toHaveBeenCalledWith("view");
        });

        it("does not offer to filter query results in notebook mode", () => {
          setup({ card, queryBuilderMode: "notebook" });
          expect(
            screen.queryByTestId("filters-visibility-control"),
          ).not.toBeInTheDocument();
        });

        it("does not offer to filter query in detail view", () => {
          setup({ card, isObjectDetail: true, queryBuilderMode: "view" });
          expect(
            screen.queryByTestId("filters-visibility-control"),
          ).not.toBeInTheDocument();
        });

        it("does not offer to summarize query results in notebook mode", () => {
          setup({ card, queryBuilderMode: "notebook" });
          expect(screen.queryByText("Summarize")).not.toBeInTheDocument();
        });

        it("does not offer to summarize query in detail view", () => {
          setup({ card, isObjectDetail: true });
          expect(screen.queryByText("Summarize")).not.toBeInTheDocument();
        });

        it("offers to view the SQL in notebook mode with native write permissions", () => {
          setup({
            card,
            queryBuilderMode: "notebook",
            result: createMockDataset(),
          });
          expect(
            screen.getByRole("switch", { name: "View SQL" }),
          ).toBeInTheDocument();
        });

        it("does not offer to view the SQL in notebook mode without native write permissions, like on the instance analytics database (metabase#49904)", () => {
          setup({
            card,
            queryBuilderMode: "notebook",
            result: createMockDataset(),
            database: createSampleDatabase({ native_permissions: "none" }),
          });
          expect(screen.getByTestId("notebook-button")).toBeInTheDocument();
          expect(
            screen.queryByRole("switch", { name: "View SQL" }),
          ).not.toBeInTheDocument();
        });
      });
    });
  });

  describe("Native", () => {
    NATIVE_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        it("does not offer to filter query results", () => {
          setup({ card, queryBuilderMode: "view" });
          expect(
            screen.queryByTestId("filters-visibility-control"),
          ).not.toBeInTheDocument();
        });

        it("does not offer to summarize query results", () => {
          setup({ card });
          expect(screen.queryByText("Summarize")).not.toBeInTheDocument();
        });

        it("does not offer to refresh query results if native editor is open", () => {
          setup({ card, isNativeEditorOpen: true });
          expect(
            screen.queryByLabelText("refresh icon"),
          ).not.toBeInTheDocument();
        });
      });
    });
  });

  describe("Saved", () => {
    SAVED_QUESTIONS_TEST_CASES.forEach((testCase) => {
      const { card, questionType } = testCase;

      describe(questionType, () => {
        beforeEach(() => {
          fetchMock.get("path:/api/collection/root", {
            id: "root",
            name: "Our analytics",
          });
        });

        it("calls save function on title update", async () => {
          const { onSave } = setup({ card });
          const title = screen.getByTestId("saved-question-header-title");
          await userEvent.clear(title);
          await userEvent.type(title, "New Title{enter}");
          expect(title).toHaveValue("New Title");
          title.blur();
          expect(onSave).toHaveBeenCalled();
        });

        it("shows bookmark and action buttons", () => {
          setup({ card });
          expect(
            screen.getByTestId("qb-header-info-button"),
          ).toBeInTheDocument();
        });
      });
    });
  });

  describe("refresh shortcut", () => {
    // `r` is the key of the "query-builder-data-refresh" shortcut.
    const pressRefreshKey = () => userEvent.keyboard("r");

    const mockCancelQuery = () =>
      jest.fn<ReturnType<CancelQuery>, Parameters<CancelQuery>>();

    it('cancels a running query when "r" is pressed', async () => {
      const cancelQuery = mockCancelQuery();
      const { runQuestionQuery } = setupWithKBar({
        card: getAdHocQuestionCard(),
        queryBuilderMode: "view",
        isRunning: true,
        cancelQuery,
      });

      await pressRefreshKey();

      expect(cancelQuery).toHaveBeenCalledTimes(1);
      expect(runQuestionQuery).not.toHaveBeenCalled();
    });

    it('runs the query without cache when "r" is pressed and no query runs', async () => {
      const cancelQuery = mockCancelQuery();
      const { runQuestionQuery } = setupWithKBar({
        card: getAdHocQuestionCard(),
        queryBuilderMode: "view",
        isRunning: false,
        cancelQuery,
      });

      await pressRefreshKey();

      expect(runQuestionQuery).toHaveBeenCalledTimes(1);
      expect(runQuestionQuery).toHaveBeenCalledWith({ ignoreCache: true });
      expect(cancelQuery).not.toHaveBeenCalled();
    });

    it("uses the latest isRunning without re-registering", async () => {
      const cancelQuery = mockCancelQuery();
      const { props, rerender, getRegistrationsOf, runQuestionQuery } =
        setupWithKBar({
          card: getAdHocQuestionCard(),
          queryBuilderMode: "view",
          isRunning: false,
          cancelQuery,
        });
      const getRefreshRegistrations = () =>
        getRegistrationsOf("query-builder-data-refresh");
      expect(getRefreshRegistrations()).toHaveLength(1);

      rerender(<ViewTitleHeader {...props} isRunning />);
      await pressRefreshKey();

      expect(getRefreshRegistrations()).toHaveLength(1);
      expect(cancelQuery).toHaveBeenCalledTimes(1);
      expect(runQuestionQuery).not.toHaveBeenCalled();
    });

    it("has no refresh shortcut in the notebook", async () => {
      const cancelQuery = mockCancelQuery();
      const { props, rerender, getRegistrationsOf, runQuestionQuery } =
        setupWithKBar({
          card: getAdHocQuestionCard(),
          queryBuilderMode: "view",
          isRunning: false,
          cancelQuery,
        });
      expect(getRegistrationsOf("query-builder-data-refresh")).toHaveLength(1);

      rerender(<ViewTitleHeader {...props} queryBuilderMode="notebook" />);
      await pressRefreshKey();

      expect(runQuestionQuery).not.toHaveBeenCalled();
      expect(cancelQuery).not.toHaveBeenCalled();
    });
  });
});

describe("ViewHeader | Ad-hoc GUI question", () => {
  it("does not open details sidebar on table name click", async () => {
    const { onOpenModal } = setupAdHoc();
    const tableName = ORDERS_TABLE.display_name;

    fireEvent.click(await screen.findByText(tableName));

    expect(onOpenModal).not.toHaveBeenCalled();
  });

  it("does not render bookmark and action buttons", () => {
    setupAdHoc();
    expect(
      screen.queryByTestId("qb-header-info-button"),
    ).not.toBeInTheDocument();
  });

  describe("required filter", () => {
    function createSummarizedAdHocCard({
      withRequiredFilter,
    }: {
      withRequiredFilter: boolean;
    }): Card {
      return createMockCard({
        id: undefined,
        visualization_settings: {},
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [
              {
                source: { type: "table", id: ORDERS_ID },
                filters: withRequiredFilter
                  ? [
                      {
                        type: "operator",
                        operator: ">",
                        args: [
                          { type: "column", fieldId: ORDERS.CREATED_AT },
                          { type: "literal", value: "2024-01-01" },
                        ],
                      },
                    ]
                  : [],
                aggregations: [
                  { type: "operator", operator: "count", args: [] },
                ],
              },
            ],
          }),
        ),
      });
    }

    it.each([false, true])(
      "on title click with required filter=%s, opens save modal accordingly",
      async (withRequiredFilter) => {
        const card = createSummarizedAdHocCard({ withRequiredFilter });
        const { onOpenModal } = setup({
          card,
          storeCard: card,
          database: createRequiredFilterDatabase({
            required_filter_default: null,
          }),
          isDirty: true,
        });

        await userEvent.click(screen.getByText("Count"));
        expect(onOpenModal.mock.calls).toEqual(
          withRequiredFilter ? [["save"]] : [],
        );
      },
    );

    it("disables Save with a save-as-new tooltip when editing the query of a read-only pre-existing unfiltered question", async () => {
      const { database, tableQuery } = createRequiredFilterFixture({
        required_filter_default: null,
      });
      const originalCard = createMockCard({
        id: 42,
        name: "Old Orders",
        created_at: BEFORE_RULE,
        can_write: false,
        display: "table",
        dataset_query: Lib.toJsQuery(tableQuery),
      });
      const editedCard = createMockCard({
        ...originalCard,
        dataset_query: Lib.toJsQuery(Lib.limit(tableQuery, 0, 10)),
      });

      const { onOpenModal } = setup({
        card: editedCard,
        storeCard: editedCard,
        storeOriginalCard: originalCard,
        database,
        isSaved: true,
        isDirty: true,
      });

      const saveButton = screen.getByTestId("qb-save-button");
      expect(saveButton).toHaveAttribute("aria-disabled", "true");
      await userEvent.click(saveButton);
      expect(onOpenModal).not.toHaveBeenCalled();

      await userEvent.hover(saveButton);
      expect(
        await screen.findByText(
          "Add a filter on Created At to save as a new question",
        ),
      ).toBeInTheDocument();
    });
  });

  describe("filters", () => {
    const card = getAdHocQuestionCard(FILTERED_GUI_QUESTION);

    it("shows all filters by default", () => {
      window.overrideIsWithinIframe = true;
      setup({ card, queryBuilderMode: "view" });
      expect(screen.getByText("Total is less than 50")).toBeInTheDocument();
      expect(screen.getByText("Tax is not empty")).toBeInTheDocument();
    });

    it("hides filters while the formula bar is open and restores them on close", async () => {
      const pillTexts = ["Total<50", "Taxnot empty"];
      const { viewTitleHeaderProps, storeInitialState } = buildSetup({
        card,
        queryBuilderMode: "view",
      });
      renderWithProviders(
        <FormulaBarSlotProvider>
          <FormulaBarControls />
          <ViewTitleHeader {...viewTitleHeaderProps} />
        </FormulaBarSlotProvider>,
        { withRouter: true, storeInitialState },
      );
      await waitFor(() => expect(getPillTexts()).toEqual(pillTexts));

      await userEvent.click(
        screen.getByRole("button", { name: "Open formula" }),
      );
      expect(getPillTexts()).toEqual([]);

      await userEvent.click(
        screen.getByRole("button", { name: "Close formula" }),
      );
      await waitFor(() => expect(getPillTexts()).toEqual(pillTexts));
    });

    it("can collapse and expand filters", async () => {
      window.overrideIsWithinIframe = true;
      setup({ card, queryBuilderMode: "view" });

      fireEvent.click(screen.getByTestId("filters-visibility-control"));

      expect(
        screen.queryByText("Total is less than 50"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText("Tax is not empty")).not.toBeInTheDocument();

      fireEvent.click(screen.getByTestId("filters-visibility-control"));

      expect(screen.getByText("Total is less than 50")).toBeInTheDocument();
      expect(screen.getByText("Tax is not empty")).toBeInTheDocument();
    });

    it("does not show filters in notebook mode", () => {
      setup({ card, queryBuilderMode: "notebook" });

      expect(
        screen.queryByTestId("filters-visibility-control"),
      ).not.toBeInTheDocument();
      expect(screen.queryByTestId("qb-filters-panel")).not.toBeInTheDocument();
    });

    it("hides the close notebook editor for brand new questions", () => {
      setup({
        card,
        queryBuilderMode: "notebook",
      });
      expect(screen.queryByLabelText("notebook icon")).not.toBeInTheDocument();
      expect(screen.queryByTestId("notebook-button")).not.toBeInTheDocument();
    });

    it("shows the close notebook editor once a new question has results", () => {
      setup({
        card,
        queryBuilderMode: "notebook",
        result: createMockDataset(),
      });
      expect(screen.getByTestId("notebook-button")).toBeInTheDocument();
    });
  });
});

describe("View Header | Saved GUI question", () => {
  it("shows the source table breadcrumb for a question with a post-aggregation filter (metabase#30056)", async () => {
    setupTableEndpoints(createPeopleTable());
    setup({
      card: getSavedGUIQuestionCard(POST_AGGREGATION_FILTER_GUI_QUESTION),
      queryBuilderMode: "view",
    });

    const header = screen.getByTestId("qb-header-left-side");
    expect(await within(header).findByText("People")).toBeInTheDocument();
  });

  describe("filters", () => {
    const card = getSavedGUIQuestionCard(FILTERED_GUI_QUESTION);

    it("shows filters collapsed by default", () => {
      setup({ card, queryBuilderMode: "view" });

      expect(
        screen.getByTestId("filters-visibility-control"),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("qb-filters-panel")).not.toBeInTheDocument();
    });

    it("can collapse and expand filters", () => {
      window.overrideIsWithinIframe = true;
      setup({ card, queryBuilderMode: "view" });

      fireEvent.click(screen.getByTestId("filters-visibility-control"));

      expect(screen.getByText("Total is less than 50")).toBeInTheDocument();
      expect(screen.getByText("Tax is not empty")).toBeInTheDocument();

      fireEvent.click(screen.getByTestId("filters-visibility-control"));

      expect(
        screen.queryByText("Total is less than 50"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText("Tax is not empty")).not.toBeInTheDocument();
    });

    it("does not show filters in notebook mode", () => {
      setup({ card, queryBuilderMode: "notebook" });

      expect(
        screen.queryByTestId("filters-visibility-control"),
      ).not.toBeInTheDocument();
      expect(screen.queryByTestId("qb-filters-panel")).not.toBeInTheDocument();
    });

    it("keeps custom columns that use aggregations when removing a filter from the previous stage (metabase#13857, metabase#14193)", async () => {
      window.overrideIsWithinIframe = true;
      const { updateQuestion } = setup({
        card: getSavedGUIQuestionCard(FILTERED_MULTI_STAGE_GUI_QUESTION),
        queryBuilderMode: "view",
      });

      const filtersControl = screen.getByTestId("filters-visibility-control");
      expect(filtersControl).toHaveTextContent(/^1$/);
      await userEvent.click(filtersControl);

      const filterPill = await screen.findByText("Subtotal is greater than 0");
      await userEvent.click(within(filterPill).getByLabelText("Remove"));

      expect(updateQuestion).toHaveBeenCalledTimes(1);
      const [nextQuestion, options]: Parameters<
        ComponentProps<typeof ViewTitleHeader>["updateQuestion"]
      > = updateQuestion.mock.lastCall;
      expect(options).toEqual({ run: true });
      const nextQuery = nextQuestion.query();
      expect(Lib.stageCount(nextQuery)).toBe(2);
      expect(Lib.filters(nextQuery, 0)).toHaveLength(0);
      expect(
        Lib.aggregations(nextQuery, 0).map(
          (aggregation) =>
            Lib.displayInfo(nextQuery, 0, aggregation).displayName,
        ),
      ).toEqual(["Sum of Total", "13857_CE"]);
      expect(
        Lib.expressions(nextQuery, 1).map(
          (expression) => Lib.displayInfo(nextQuery, 1, expression).displayName,
        ),
      ).toEqual(["Double the fun", "13857_CC"]);
    });
  });
});

describe("View Header | native question without write permissions on database (eg user without self serve data permissions)", () => {
  const database = createSampleDatabase({ native_permissions: "none" });

  it("does not display question database", () => {
    const { question } = setupNative({ database });
    const databaseName = checkNotNull(
      Lib.databaseDisplayInfo(question.query()),
    ).displayName;
    expect(screen.queryByText(databaseName)).not.toBeInTheDocument();
  });

  it("does not offer to explore query results", () => {
    setupNative({ database });
    expect(screen.queryByText("Explore results")).not.toBeInTheDocument();
  });
});

describe("View Header | Not saved native question", () => {
  it("does not display question database", () => {
    const { question } = setupNative();
    const databaseName = checkNotNull(
      Lib.databaseDisplayInfo(question.query()),
    ).displayName;
    expect(screen.queryByText(databaseName)).not.toBeInTheDocument();
  });

  it("does not offer to explore query results", () => {
    setupNative();
    expect(screen.queryByText("Explore results")).not.toBeInTheDocument();
  });

  it("does not let the question be saved before a database is selected (metabase#18148)", async () => {
    const { onOpenModal } = setup({
      card: createAdHocNativeCard({
        dataset_query: {
          ...Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
            query: "select foo",
          }),
          database: null,
        },
      }),
      isDirty: true,
    });

    const saveButton = screen.getByTestId("qb-save-button");
    expect(saveButton).toHaveAttribute("aria-disabled", "true");

    await userEvent.click(saveButton);
    expect(onOpenModal).not.toHaveBeenCalled();
  });

  it("does not show an empty tooltip on the disabled save button of an empty query (metabase#51035)", async () => {
    setup({
      card: getEmptyNativeQuestionCard({ database: SAMPLE_DB_ID }),
      isDirty: true,
    });

    const saveButton = screen.getByTestId("qb-save-button");
    expect(saveButton).toHaveAttribute("aria-disabled", "true");

    await userEvent.hover(saveButton);
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  describe.each(["dimension", "temporal-unit"] as const)(
    "%s template tag without a field",
    (type) => {
      const UNMAPPED_TAG_ERROR =
        'The variable "my_filter" needs to be mapped to a field.';

      it("does not let the question be saved and explains why", async () => {
        const { onOpenModal } = setup({
          card: getNativeQuestionCardWithUnmappedTag(type),
          isDirty: true,
        });

        const saveButton = screen.getByTestId("qb-save-button");
        expect(saveButton).toHaveAttribute("aria-disabled", "true");

        await userEvent.hover(saveButton);
        expect(await screen.findByRole("tooltip")).toHaveTextContent(
          UNMAPPED_TAG_ERROR,
        );

        await userEvent.click(saveButton);
        expect(onOpenModal).not.toHaveBeenCalled();
      });
    },
  );
});

describe("View Header | Saved native question", () => {
  it("displays database a question is using", () => {
    const { question } = setupSavedNative();
    const databaseName = checkNotNull(
      Lib.databaseDisplayInfo(question.query()),
    ).displayName;
    expect(screen.getByText(databaseName)).toBeInTheDocument();
  });

  it("offers to explore query results", () => {
    setupSavedNative();
    expect(screen.getByText("Explore results")).toBeInTheDocument();
  });

  it("doesn't offer to explore results if nested queries are disabled", () => {
    setupSavedNative({ settings: { enableNestedQueries: false } });
    expect(screen.queryByText("Explore results")).not.toBeInTheDocument();
  });

  it("doesn't offer to explore results without data permissions (metabase#20044)", () => {
    setupSavedNative({ database: null });
    expect(screen.queryByText("Explore results")).not.toBeInTheDocument();
  });

  it("doesn't offer to explore results if the database doesn't support nested queries (metabase#22822)", () => {
    setupSavedNative({
      database: createSampleDatabase({
        features: _.without(COMMON_DATABASE_FEATURES, "nested-queries"),
      }),
    });
    expect(screen.queryByText("Explore results")).not.toBeInTheDocument();
  });
});

describe("View Header | Read only permissions", () => {
  it("should disable the input field for the question title", () => {
    setup({ card: getSavedGUIQuestionCard({ can_write: false }) });
    expect(screen.queryByTestId("saved-question-header-title")).toBeDisabled();
  });
});

describe("View Header | Hidden tables", () => {
  it("should show the View-only badge when the source table is hidden", async () => {
    setup({
      hideOrdersTable: true,
      card: getSavedGUIQuestionCard({ can_write: false }),
    });
    expect(await screen.findByText("View-only")).toBeInTheDocument();
  });

  it("should show the View-only badge when a joined table is hidden", async () => {
    setup({
      hideOrdersTable: true,
      card: getSavedGUIQuestionCard({
        can_write: false,
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [
              {
                source: { type: "table", id: PRODUCTS_ID },
                joins: [
                  {
                    source: { type: "table", id: ORDERS_ID },
                    strategy: "left-join",
                    alias: "Orders",
                    conditions: [
                      {
                        operator: "=",
                        left: { type: "column", name: "ID" },
                        right: { type: "column", name: "PRODUCT_ID" },
                      },
                    ],
                  },
                ],
              },
            ],
          }),
        ),
      }),
    });
    expect(await screen.findByText("View-only")).toBeInTheDocument();
  });
});

describe("View Header | Inaccessible Cards", () => {
  it("should show the View-only badge when the source question is inaccessible", async () => {
    const sourceCard = createMockCard({ id: 123, dataset_query: ORDERS_QUERY });
    const provider = createMetadataProvider({
      metadata: createMockMetadata({
        databases: [createSampleDatabase()],
        questions: [sourceCard],
      }),
    });
    setup({
      card: getSavedGUIQuestionCard({
        can_write: false,
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(provider, {
            stages: [
              {
                source: { type: "card", id: sourceCard.id },
                joins: [
                  {
                    source: { type: "table", id: ORDERS_ID },
                    strategy: "left-join",
                    alias: "Orders",
                    conditions: [
                      {
                        operator: "=",
                        left: { type: "column", name: "ID" },
                        right: { type: "column", name: "PRODUCT_ID" },
                      },
                    ],
                  },
                ],
              },
            ],
          }),
        ),
      }),
    });
    expect(await screen.findByText("View-only")).toBeInTheDocument();
  });
});

describe("View Header | Summarize sidebar entry point", () => {
  const SUMMARIZE_SHORTCUT_ID = "query-builder-toggle-summarize-sidebar";
  // `s` is the key of the summarize shortcut.
  const pressSummarizeKey = () => userEvent.keyboard("s");
  const querySummarizeButton = () =>
    screen.queryByRole("button", { name: /Summarize/ });

  const NOT_OFFERED_CASES: { name: string; opts: SetupOpts }[] = [
    {
      name: "an unsaved native question",
      opts: { card: getNativeQuestionCard() },
    },
    {
      name: "a saved native question",
      opts: { card: getSavedNativeQuestionCard() },
    },
    {
      name: "a read-only question on a database the user can't query",
      opts: { card: getSavedGUIQuestionCard(), database: null },
    },
    {
      name: "a read-only question on a hidden table",
      opts: { card: getSavedGUIQuestionCard(), hideOrdersTable: true },
    },
    {
      name: "an archived question",
      opts: { card: getSavedGUIQuestionCard({ archived: true }) },
    },
  ];

  it("opens the sidebar from the Summarize button", async () => {
    const { editSummary } = setup({
      card: getSavedGUIQuestionCard(),
      queryBuilderMode: "view",
    });

    await userEvent.click(screen.getByRole("button", { name: /Summarize/ }));

    expect(editSummary).toHaveBeenCalledTimes(1);
  });

  it("opens the sidebar from the keyboard shortcut", async () => {
    const { editSummary, getRegistrationsOf } = setupWithKBar({
      card: getSavedGUIQuestionCard(),
      queryBuilderMode: "view",
    });
    expect(getRegistrationsOf(SUMMARIZE_SHORTCUT_ID)).toHaveLength(1);

    await pressSummarizeKey();

    expect(editSummary).toHaveBeenCalledTimes(1);
  });

  it("tracks the sidebar opened from the Summarize button", async () => {
    const trackSimpleEvent = jest
      .spyOn(Analytics, "trackSimpleEvent")
      .mockClear();
    const card = getSavedGUIQuestionCard();
    setup({ card, queryBuilderMode: "view" });

    await userEvent.click(screen.getByRole("button", { name: /Summarize/ }));

    expect(trackSimpleEvent.mock.calls).toEqual([
      [
        {
          event: "summary_sidebar_opened",
          triggered_from: "summarize_button",
          event_detail: "empty",
          target_id: card.id,
        },
      ],
    ]);
  });

  it("tracks the sidebar opened from the keyboard shortcut", async () => {
    const trackSimpleEvent = jest
      .spyOn(Analytics, "trackSimpleEvent")
      .mockClear();
    const card = getSavedGUIQuestionCard();
    setupWithKBar({ card, queryBuilderMode: "view" });

    await pressSummarizeKey();

    const sidebarOpenedEvents = trackSimpleEvent.mock.calls
      .map(([event]) => event)
      .filter(({ event }) => event === "summary_sidebar_opened");
    expect(sidebarOpenedEvents).toEqual([
      {
        event: "summary_sidebar_opened",
        triggered_from: "keyboard_shortcut",
        event_detail: "empty",
        target_id: card.id,
      },
    ]);
  });

  it("doesn't track the Summarize button closing the sidebar", async () => {
    const trackSimpleEvent = jest
      .spyOn(Analytics, "trackSimpleEvent")
      .mockClear();
    const { onCloseSummary } = setup({
      card: getSavedGUIQuestionCard(),
      queryBuilderMode: "view",
      isShowingSummarySidebar: true,
    });

    await userEvent.click(screen.getByRole("button", { name: /Summarize/ }));

    expect(onCloseSummary).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).not.toHaveBeenCalled();
  });

  it("is offered for a saved question the user can query but can't overwrite", () => {
    setup({
      card: getSavedGUIQuestionCard({ can_write: false }),
      queryBuilderMode: "view",
    });

    expect(querySummarizeButton()).toBeInTheDocument();
  });

  it.each(NOT_OFFERED_CASES)("is not offered for $name", async ({ opts }) => {
    const { editSummary, getRegistrationsOf } = setupWithKBar({
      ...opts,
      queryBuilderMode: "view",
    });

    expect(querySummarizeButton()).not.toBeInTheDocument();
    expect(getRegistrationsOf(SUMMARIZE_SHORTCUT_ID)).toHaveLength(0);

    await pressSummarizeKey();

    expect(editSummary).not.toHaveBeenCalled();
  });
});

describe("View Header | Legacy filters in embedding", () => {
  const FILTERED_CARD = getAdHocQuestionCard(FILTERED_GUI_QUESTION);

  beforeEach(() => {
    window.overrideIsWithinIframe = true;
  });

  it("does not offer to filter an archived question", () => {
    setup({
      card: getSavedGUIQuestionCard({
        ...FILTERED_GUI_QUESTION,
        archived: true,
      }),
      queryBuilderMode: "view",
    });
    expect(
      screen.queryByTestId("question-filter-header"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("filters-visibility-control"),
    ).not.toBeInTheDocument();
  });

  it("does not show filters in notebook mode", () => {
    setup({ card: FILTERED_CARD, queryBuilderMode: "notebook" });
    expect(screen.queryByText("Total is less than 50")).not.toBeInTheDocument();
    expect(screen.queryByText("Tax is not empty")).not.toBeInTheDocument();
  });

  it("shows filters of a saved question collapsed by default", () => {
    setup({
      card: getSavedGUIQuestionCard(FILTERED_GUI_QUESTION),
      queryBuilderMode: "view",
    });
    expect(
      screen.getByTestId("filters-visibility-control"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Total is less than 50")).not.toBeInTheDocument();
    expect(screen.queryByText("Tax is not empty")).not.toBeInTheDocument();
  });

  it("hides filters while the formula bar is open and restores them on close", async () => {
    const { viewTitleHeaderProps, storeInitialState } = buildSetup({
      card: FILTERED_CARD,
      queryBuilderMode: "view",
    });
    renderWithProviders(
      <FormulaBarSlotProvider>
        <FormulaBarControls />
        <ViewTitleHeader {...viewTitleHeaderProps} />
      </FormulaBarSlotProvider>,
      { withRouter: true, storeInitialState },
    );
    expect(screen.getByText("Total is less than 50")).toBeInTheDocument();
    expect(screen.getByText("Tax is not empty")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Open formula" }));
    expect(screen.queryByText("Total is less than 50")).not.toBeInTheDocument();
    expect(screen.queryByText("Tax is not empty")).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Close formula" }),
    );
    expect(screen.getByText("Total is less than 50")).toBeInTheDocument();
    expect(screen.getByText("Tax is not empty")).toBeInTheDocument();
  });
});

describe("View Header | Filter bar", () => {
  const FILTER_COUNT = 2;

  const setupFilterBar = async ({ card }: Pick<SetupOpts, "card">) => {
    setupWithKBar({ card, queryBuilderMode: "view" });
    await act(() => Promise.resolve());
  };

  const getFilterButton = () =>
    screen.getByTestId("filters-visibility-control");
  const clickFilterButton = () => userEvent.click(getFilterButton());
  const pressFilterKey = () => userEvent.keyboard("f");

  const setupTracking = () =>
    jest.spyOn(Analytics, "trackSimpleEvent").mockClear();

  const getOpenedEvents = (
    trackSimpleEvent: ReturnType<typeof setupTracking>,
  ) =>
    trackSimpleEvent.mock.calls
      .map(([event]) => event)
      .filter(({ event }) => event === "filter_bar_opened");

  const OPEN_CASES = [
    { name: "the button", open: clickFilterButton },
    { name: "the F key", open: pressFilterKey },
  ];

  it("shows an open bar without the focus for an unsaved question", async () => {
    await setupFilterBar({ card: getAdHocQuestionCard() });

    expect(getFilterButton()).toHaveTextContent("Hide filters");
    expect(getEditor()).not.toHaveFocus();
  });

  it.each(OPEN_CASES)(
    "opens a bar with no filters with the focus from $name",
    async ({ open }) => {
      await setupFilterBar({ card: getSavedGUIQuestionCard() });
      expect(getFilterButton()).toHaveTextContent(/^Filter$/);

      await open();

      expect(getFilterButton()).toHaveTextContent("Hide filters");
      expect(getEditor()).toHaveFocus();
    },
  );

  it.each(OPEN_CASES)(
    "opens a bar with filters without the focus from $name",
    async ({ open }) => {
      await setupFilterBar({
        card: getSavedGUIQuestionCard(FILTERED_GUI_QUESTION),
      });
      expect(getFilterButton()).toHaveTextContent("Show filters");

      await open();

      expect(getFilterButton()).toHaveTextContent("Hide filters");
      expect(getPillTexts()).toHaveLength(FILTER_COUNT);
      expect(getEditor()).not.toHaveFocus();
    },
  );

  it("focuses an open bar from the F key", async () => {
    await setupFilterBar({ card: getAdHocQuestionCard(FILTERED_GUI_QUESTION) });

    await pressFilterKey();

    expect(getPillTexts()).toHaveLength(FILTER_COUNT);
    expect(getEditor()).toHaveFocus();
  });

  it("toggles a bar without the focus from Shift+F", async () => {
    await setupFilterBar({ card: getSavedGUIQuestionCard() });

    await userEvent.keyboard("{Shift>}F{/Shift}");

    expect(getFilterButton()).toHaveTextContent("Hide filters");
    expect(getEditor()).not.toHaveFocus();

    await userEvent.keyboard("{Shift>}F{/Shift}");

    expect(getFilterButton()).toHaveTextContent(/^Filter$/);
  });

  it.each([
    { name: "the button", open: clickFilterButton, source: "filter_button" },
    { name: "the F key", open: pressFilterKey, source: "keyboard_shortcut" },
    {
      name: "Shift+F",
      open: () => userEvent.keyboard("{Shift>}F{/Shift}"),
      source: "keyboard_shortcut",
    },
  ])("tracks opening a bar from $name", async ({ open, source }) => {
    const trackSimpleEvent = setupTracking();
    const card = getSavedGUIQuestionCard();
    await setupFilterBar({ card });

    await open();

    expect(getOpenedEvents(trackSimpleEvent)).toEqual([
      {
        event: "filter_bar_opened",
        triggered_from: source,
        target_id: card.id,
      },
    ]);
  });

  it("does not track focusing or collapsing an open bar", async () => {
    const trackSimpleEvent = setupTracking();
    await setupFilterBar({ card: getAdHocQuestionCard(FILTERED_GUI_QUESTION) });

    await pressFilterKey();
    await clickFilterButton();

    expect(getFilterButton()).toHaveTextContent("Show filters");
    expect(getOpenedEvents(trackSimpleEvent)).toEqual([]);
  });

  it("collapses an open bar from the button", async () => {
    await setupFilterBar({ card: getAdHocQuestionCard(FILTERED_GUI_QUESTION) });

    await clickFilterButton();

    expect(getFilterButton()).toHaveTextContent("Show filters");
    expect(getPillTexts()).toHaveLength(0);
  });
});
