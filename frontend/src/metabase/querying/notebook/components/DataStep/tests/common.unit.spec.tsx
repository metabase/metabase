import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import {
  setupCardEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionItemsEndpoint,
  setupLibraryEndpoints,
  setupRootCollectionItemsEndpoint,
} from "__support__/server-mocks";
import { fireEvent, getIcon, screen, waitFor, within } from "__support__/ui";
import { mockGetBoundingClientRect } from "__support__/utils";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import {
  getLastSearchParams,
  typeSearchText,
} from "metabase/common/components/Pickers/tests/search";
import { METAKEY, isTouchDevice } from "metabase/utils/browser";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  columnFinder,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card, CardType, IconName } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockCollectionItem,
  createMockColumn,
  createMockDatabase,
  createMockField,
  createMockRecentCollectionItem,
  createMockSearchResult,
  createMockTable,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  REVIEWS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  DEFAULT_QUESTION,
  createMockNotebookStep,
  createSampleTableQuery,
  getColumnNames,
} from "../../../test-utils";

import { type SetupOpts, setup as baseSetup } from "./setup";

jest.mock("metabase/utils/browser", () => ({
  ...jest.requireActual("metabase/utils/browser"),
  isTouchDevice: jest.fn(() => false),
}));

const findAggregationOperator = (
  query: Lib.Query,
  operatorShortName: string,
) => {
  const operators = Lib.availableAggregationOperators(query, 0);
  const operator = operators.find(
    (operator) =>
      Lib.displayInfo(query, 0, operator).shortName === operatorShortName,
  );
  if (!operator) {
    throw new Error(`Could not find aggregation operator ${operatorShortName}`);
  }
  return operator;
};

const createQueryWithFields = (columnNames: string[]) => {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        fields: columnNames.map((name) => ({
          type: "column",
          sourceName: "ORDERS",
          name,
        })),
      },
    ],
  });
};

const createQueryWithAggregation = () => {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
  const count = findAggregationOperator(query, "count");
  const aggregation = Lib.aggregationClause(count);
  return Lib.aggregate(query, 0, aggregation);
};

const createQueryWithBreakout = () => {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
  const columns = Lib.breakoutableColumns(query, 0);
  const findColumn = columnFinder(query, columns);
  const column = findColumn("ORDERS", "TAX");
  return Lib.breakout(query, 0, column);
};

async function setup(opts: SetupOpts = {}) {
  return baseSetup({
    ...opts,
  });
}

function createNativeCard({
  id,
  name,
  type = "question",
}: Pick<Card, "id" | "name"> & { type?: CardType }) {
  return createMockCard({
    id,
    name,
    type,
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "select 1 as foo",
    }),
    result_metadata: [
      createMockColumn({
        name: "FOO",
        display_name: "FOO",
        base_type: "type/Integer",
        effective_type: "type/Integer",
      }),
    ],
  });
}

function createCardQuery(card: Card) {
  const metadata = createMockMetadata({
    databases: [createSampleDatabase()],
    questions: [card],
  });
  const metadataProvider = Lib.metadataProvider(SAMPLE_DB_ID, metadata);
  return Lib.queryFromTableOrCardMetadata(
    metadataProvider,
    checkNotNull(Lib.cardMetadata(metadataProvider, card.id)),
  );
}

const setupEmptyQuery = async () => {
  const question = Question.create({
    metadata: createMockMetadata(),
    DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
  });
  const query = question.query();
  return setup({ step: createMockNotebookStep({ query }) });
};

describe("DataStep", () => {
  const scrollBy = HTMLElement.prototype.scrollBy;

  mockGetBoundingClientRect();

  beforeAll(() => {
    HTMLElement.prototype.scrollBy = jest.fn();
    // needed for @tanstack/react-virtual, see https://github.com/TanStack/virtual/issues/29#issuecomment-657519522
    // position fields are zeroed so floating-ui (Mantine popovers) does not
    // compute a `NaN` offset from the otherwise-undefined `top`/`left`.
    HTMLElement.prototype.getBoundingClientRect = jest.fn().mockReturnValue({
      height: 1,
      width: 1,
      top: 0,
      left: 0,
      right: 0,
      bottom: 0,
      x: 0,
      y: 0,
    });
  });

  afterAll(() => {
    HTMLElement.prototype.scrollBy = scrollBy;

    jest.resetAllMocks();
  });

  it("should render without a table selected", async () => {
    await setupEmptyQuery();

    expect(await screen.findByTestId("mini-picker")).toBeInTheDocument(); // popover
    expect(
      await screen.findByPlaceholderText(/search for tables and more/i),
    ).toBeInTheDocument(); // search input
  });

  it("should not open data picker in read-only mode without source table (metabase#76815)", async () => {
    const question = Question.create({
      metadata: createMockMetadata(),
      DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
    });
    await setup({
      step: createMockNotebookStep({ query: question.query() }),
      readOnly: true,
    });

    expect(
      screen.getByPlaceholderText(/search for tables and more/i),
    ).toBeDisabled();
    expect(screen.queryByTestId("mini-picker")).not.toBeInTheDocument();
  });

  it("should render with a selected table", async () => {
    await setup();

    expect(screen.getByText("Orders")).toBeInTheDocument();
    expect(getIcon("table")).toBeInTheDocument();

    expect(
      screen.queryByText("Pick your starting data"),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("Sample Database")).not.toBeInTheDocument();
    expect(screen.queryByText("Products")).not.toBeInTheDocument();
    expect(screen.queryByText("People")).not.toBeInTheDocument();
  });

  it.each<{ type: CardType; icon: IconName }>([
    { type: "question", icon: "table2" },
    { type: "model", icon: "model" },
  ])("should render with a selected card", async ({ type, icon }) => {
    const card = createMockCard({
      id: 1,
      type,
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    });
    const metadata = createMockMetadata({
      databases: [createSampleDatabase()],
      questions: [card],
    });
    const metadataProvider = Lib.metadataProvider(SAMPLE_DB_ID, metadata);
    const query = Lib.queryFromTableOrCardMetadata(
      metadataProvider,
      checkNotNull(Lib.cardMetadata(metadataProvider, card.id)),
    );
    const step = createMockNotebookStep({ query });
    await setup({ step });

    expect(screen.getByText(card.name)).toBeInTheDocument();
    expect(getIcon(icon)).toBeInTheDocument();
  });

  it("should show the source table in the mini picker and in the data picker", async () => {
    await setup({
      step: createMockNotebookStep({
        query: Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: REVIEWS_ID } }],
        }),
      }),
    });

    expect(screen.getByTestId("data-step-cell")).toHaveTextContent(/^Reviews$/);
    await userEvent.click(screen.getByText("Reviews"));

    const miniPicker = await screen.findByTestId("mini-picker");
    expect(
      await within(miniPicker).findByTestId("mini-picker-header"),
    ).toHaveTextContent("Sample Database");
    expect(await within(miniPicker).findByText("Reviews")).toBeInTheDocument();
    expect(await within(miniPicker).findByText("Orders")).toBeInTheDocument();

    await userEvent.click(within(miniPicker).getByTestId("mini-picker-header"));
    await userEvent.click(await within(miniPicker).findByText("Browse all"));

    const modal = await screen.findByTestId("entity-picker-modal");
    await waitFor(() =>
      expect(getPickerItem(modal, 2, "Reviews")).toHaveAttribute(
        "data-active",
        "true",
      ),
    );
    expect(getPickerItem(modal, 1, "Sample Database")).toHaveAttribute(
      "data-active",
      "true",
    );
    expect(getPickerItem(modal, 2, "Orders")).not.toHaveAttribute(
      "data-active",
    );
  });

  it("should show a model source in the mini picker (metabase#39699)", async () => {
    const collectionId = 9;
    const collection = createMockCollection({
      id: collectionId,
      name: "Second collection",
      effective_location: "/",
    });
    const model = createMockCard({
      id: 20,
      name: "GUI Model",
      type: "model",
      collection_id: collection.id,
      collection,
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: REVIEWS_ID } }],
      }),
    });
    setupCardEndpoints(model);
    setupCollectionItemsEndpoint({
      collection: { id: "root" },
      collectionItems: [
        createMockCollectionItem({
          id: collectionId,
          model: "collection",
          name: collection.name,
          location: "/",
          here: ["dataset"],
        }),
      ],
    });
    setupCollectionItemsEndpoint({
      collection,
      collectionItems: [
        createMockCollectionItem({
          id: 21,
          model: "dataset",
          name: "Other Model",
          collection_id: collection.id,
        }),
        createMockCollectionItem({
          id: model.id,
          model: "dataset",
          name: model.name,
          collection_id: collection.id,
        }),
      ],
    });
    await setup({
      step: createMockNotebookStep({ query: createCardQuery(model) }),
    });

    expect(screen.getByTestId("data-step-cell")).toHaveTextContent(
      /^GUI Model$/,
    );
    await userEvent.click(screen.getByText("GUI Model"));

    const miniPicker = await screen.findByTestId("mini-picker");
    expect(
      await within(miniPicker).findByTestId("mini-picker-header"),
    ).toHaveTextContent("Second collection");
    expect(
      await within(miniPicker).findByText("GUI Model"),
    ).toBeInTheDocument();
    expect(
      await within(miniPicker).findByText("Other Model"),
    ).toBeInTheDocument();
  });

  describe("multi-schema database (metabase#39807, metabase#11958)", () => {
    const WILD_ANIMALS_ID = 101;
    const WILD_BIRDS_ID = 102;
    const DOMESTIC_ANIMALS_ID = 103;
    const MANY_DATA_TYPES_ID = 104;
    const MULTI_SCHEMA_DB_ID = 2;

    const createSchemaTable = (id: number, schema: string, name: string) =>
      createMockTable({
        id,
        db_id: MULTI_SCHEMA_DB_ID,
        schema,
        name,
        display_name: name,
        fields: [
          createMockField({
            id: id * 10,
            table_id: id,
            name: "NAME",
            display_name: "Name",
            base_type: "type/Text",
            effective_type: "type/Text",
          }),
        ],
      });

    const MULTI_SCHEMA_DB = createMockDatabase({
      id: MULTI_SCHEMA_DB_ID,
      name: "Writable Postgres12",
      tables: [
        createSchemaTable(WILD_ANIMALS_ID, "Wild", "Animals"),
        createSchemaTable(WILD_BIRDS_ID, "Wild", "Birds"),
        createSchemaTable(DOMESTIC_ANIMALS_ID, "Domestic", "Animals"),
        createSchemaTable(MANY_DATA_TYPES_ID, "public", "Many Data Types"),
      ],
    });

    const setupMultiSchema = (opts: SetupOpts = {}) => {
      const metadata = createMockMetadata({ databases: [MULTI_SCHEMA_DB] });
      const query = Lib.createTestQuery(
        Lib.metadataProvider(MULTI_SCHEMA_DB_ID, metadata),
        { stages: [{ source: { type: "table", id: WILD_ANIMALS_ID } }] },
      );
      return setup({
        step: createMockNotebookStep({ query }),
        databases: [createSampleDatabase(), MULTI_SCHEMA_DB],
        ...opts,
      });
    };

    it("should show the schema of the source table in the mini picker and in the data picker", async () => {
      await setupMultiSchema();

      expect(screen.getByTestId("data-step-cell")).toHaveTextContent(
        /^Animals$/,
      );
      await userEvent.click(screen.getByText("Animals"));

      const miniPicker = await screen.findByTestId("mini-picker");
      expect(
        await within(miniPicker).findByTestId("mini-picker-header"),
      ).toHaveTextContent("Wild");
      expect(
        await within(miniPicker).findByText("Animals"),
      ).toBeInTheDocument();
      expect(await within(miniPicker).findByText("Birds")).toBeInTheDocument();

      await userEvent.click(
        within(miniPicker).getByTestId("mini-picker-header"),
      );
      expect(
        await within(miniPicker).findByTestId("mini-picker-header"),
      ).toHaveTextContent("Writable Postgres12");
      await userEvent.click(
        within(miniPicker).getByTestId("mini-picker-header"),
      );
      await userEvent.click(await within(miniPicker).findByText("Browse all"));

      const modal = await screen.findByTestId("entity-picker-modal");
      await waitFor(() =>
        expect(getPickerItem(modal, 3, "Animals")).toHaveAttribute(
          "data-active",
          "true",
        ),
      );
      expect(getPickerItem(modal, 1, "Writable Postgres12")).toHaveAttribute(
        "data-active",
        "true",
      );
      expect(getPickerItem(modal, 2, "Wild")).toHaveAttribute(
        "data-active",
        "true",
      );
      expect(getPickerItem(modal, 2, "Domestic")).not.toHaveAttribute(
        "data-active",
      );
      expect(getPickerItem(modal, 3, "Birds")).not.toHaveAttribute(
        "data-active",
      );
    });

    it.each([
      {
        schema: "Domestic",
        table: "Animals",
        tableId: DOMESTIC_ANIMALS_ID,
        listed: ["Animals"],
        notListed: ["Birds", "Many Data Types"],
      },
      {
        schema: "public",
        table: "Many Data Types",
        tableId: MANY_DATA_TYPES_ID,
        listed: ["Many Data Types"],
        notListed: ["Animals", "Birds"],
      },
      {
        schema: "Wild",
        table: "Birds",
        tableId: WILD_BIRDS_ID,
        listed: ["Animals", "Birds"],
        notListed: ["Many Data Types"],
      },
    ])(
      "should only list and pick the tables of the $schema schema",
      async ({ schema, table, tableId, listed, notListed }) => {
        const { getNextQuery } = await setupMultiSchema();

        await userEvent.click(screen.getByText("Animals"));
        const miniPicker = await screen.findByTestId("mini-picker");
        await userEvent.click(
          await within(miniPicker).findByTestId("mini-picker-header"),
        );
        await userEvent.click(await within(miniPicker).findByText(schema));

        expect(
          await within(miniPicker).findByTestId("mini-picker-header"),
        ).toHaveTextContent(schema);
        for (const name of listed) {
          expect(await within(miniPicker).findByText(name)).toBeInTheDocument();
        }
        notListed.forEach((name) =>
          expect(within(miniPicker).queryByText(name)).not.toBeInTheDocument(),
        );
        await userEvent.click(within(miniPicker).getByText(table));

        await waitFor(() =>
          expect(Lib.primarySourceTableId(getNextQuery())).toBe(tableId),
        );
      },
    );
  });

  it("should change a table", async () => {
    const { getNextTableName } = await setup();

    await userEvent.click(screen.getByText("Orders"));
    await userEvent.click(await screen.findByText("Products"));

    expect(getNextTableName()).toBe("Products");
  });

  it("should open the data picker modal on the selected table", async () => {
    await setup();

    await userEvent.click(screen.getByText("Orders"));
    // the mini picker opens on the table's database, so go back to its root
    await userEvent.click(await screen.findByTestId("mini-picker-header"));
    const miniPicker = await screen.findByTestId("mini-picker");
    await userEvent.click(await within(miniPicker).findByText("Browse all"));

    const modal = await screen.findByRole("dialog", {
      name: "Pick your starting data",
    });
    const findLevelItem = async (level: number, name: string) =>
      within(
        await within(modal).findByTestId(`item-picker-level-${level}`),
      ).findByRole("link", { name: new RegExp(name) });
    expect(await findLevelItem(2, "Orders")).toHaveAttribute(
      "data-active",
      "true",
    );
    expect(await findLevelItem(2, "Products")).not.toHaveAttribute(
      "data-active",
      "true",
    );
  });

  it("should change to card", async () => {
    const card = createMockCard({
      id: 1,
      name: "Orders question",
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    });
    setupCardEndpoints(card);
    setupCardQueryMetadataEndpoint(
      card,
      createMockCardQueryMetadata({ databases: [createSampleDatabase()] }),
    );
    const emptyQuery = Question.create({
      metadata: createMockMetadata(),
      DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
    }).query();
    const { getNextQuery } = await setup({
      step: createMockNotebookStep({ query: emptyQuery }),
      searchItems: [
        createMockSearchResult({
          id: card.id,
          name: card.name,
          model: "card",
          database_id: SAMPLE_DB_ID,
        }),
      ],
    });

    await userEvent.type(
      await screen.findByPlaceholderText(/search for tables and more/i),
      card.name,
    );
    await userEvent.click(await screen.findByText(card.name));

    await waitFor(() => {
      expect(Lib.allSourceCardIds(getNextQuery())).toEqual([card.id]);
    });
  });

  it("should show the contents of the clicked collection when collections share a name (metabase#24660)", async () => {
    const parentCollections = [31, 32].map((id) =>
      createMockCollectionItem({
        id,
        model: "collection",
        name: "Parent",
        collection_id: null,
        location: "/",
        here: ["card"],
        below: ["card"],
      }),
    );
    setupCollectionItemsEndpoint({
      collection: { id: "root" },
      collectionItems: parentCollections,
    });
    setupCollectionItemsEndpoint({
      collection: { id: 31 },
      collectionItems: [
        createMockCollectionItem({
          id: 1,
          model: "card",
          name: "Orders",
          collection_id: 31,
        }),
      ],
    });
    setupCollectionItemsEndpoint({
      collection: { id: 32 },
      collectionItems: [
        createMockCollectionItem({
          id: 2,
          model: "card",
          name: "Orders, Count",
          collection_id: 32,
        }),
      ],
    });
    setupLibraryEndpoints();
    await setupEmptyQuery();

    await userEvent.click(
      within(await screen.findByTestId("mini-picker")).getByText("Browse all"),
    );
    const modal = await screen.findByRole("dialog");
    await userEvent.click(await within(modal).findByText("Our analytics"));
    const modalParents = await within(modal).findAllByText("Parent");
    expect(modalParents).toHaveLength(2);
    await userEvent.click(modalParents[1]);
    expect(await within(modal).findByText("Orders, Count")).toBeInTheDocument();
    await userEvent.click(modalParents[0]);
    expect(await within(modal).findByText("Orders")).toBeInTheDocument();
    expect(within(modal).queryByText("Orders, Count")).not.toBeInTheDocument();
    await userEvent.keyboard("{Escape}");
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );

    await userEvent.click(
      screen.getByPlaceholderText(/search for tables and more/i),
    );
    const miniPicker = await screen.findByTestId("mini-picker");
    await userEvent.click(await within(miniPicker).findByText("Our analytics"));
    const miniPickerParents = await within(miniPicker).findAllByText("Parent");
    expect(miniPickerParents).toHaveLength(2);
    await userEvent.click(miniPickerParents[1]);
    expect(
      await within(miniPicker).findByText("Orders, Count"),
    ).toBeInTheDocument();
    expect(within(miniPicker).queryByText("Orders")).not.toBeInTheDocument();
  });

  describe("picking a card from the data picker modal search", () => {
    const ORDERS_COUNT_QUERY = Lib.createTestJsQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    });
    const ROOT_QUESTION = createMockCard({
      id: 11,
      name: "Root question 1",
      type: "question",
      dataset_query: ORDERS_COUNT_QUERY,
    });
    const ROOT_MODEL = createMockCard({
      id: 12,
      name: "Root model 2",
      type: "model",
      dataset_query: ORDERS_COUNT_QUERY,
    });
    const ROOT_METRIC = createMockCard({
      id: 13,
      name: "Root metric 1",
      type: "metric",
      dataset_query: ORDERS_COUNT_QUERY,
    });
    const DASHBOARD_QUESTION = createMockCard({
      id: 14,
      name: "Orders Dashboard question 1",
      type: "question",
      dashboard_id: 1,
      dataset_query: ORDERS_COUNT_QUERY,
    });
    const CARDS = [ROOT_QUESTION, ROOT_MODEL, ROOT_METRIC, DASHBOARD_QUESTION];
    const SEARCH_MODELS: Record<CardType, "card" | "dataset" | "metric"> = {
      question: "card",
      model: "dataset",
      metric: "metric",
    };
    const SEARCH_ITEMS = CARDS.map((card) =>
      createMockSearchResult({
        id: card.id,
        name: card.name,
        model: SEARCH_MODELS[card.type],
        database_id: SAMPLE_DB_ID,
        collection: createMockCollection(ROOT_COLLECTION),
        dashboard:
          card.dashboard_id != null
            ? {
                id: card.dashboard_id,
                name: "Orders in a dashboard",
                moderation_status: null,
              }
            : null,
      }),
    );

    const setupCardPicking = async () => {
      CARDS.forEach((card) => {
        setupCardEndpoints(card);
        const database = createSampleDatabase();
        setupCardQueryMetadataEndpoint(
          card,
          createMockCardQueryMetadata({
            databases: [database],
            tables: database.tables,
          }),
        );
      });
      setupRootCollectionItemsEndpoint({
        rootCollectionItems: CARDS.filter(
          (card) => card.dashboard_id == null,
        ).map((card) =>
          createMockCollectionItem({
            id: card.id,
            name: card.name,
            model: SEARCH_MODELS[card.type],
          }),
        ),
      });
      const emptyQuery = Question.create({
        metadata: createMockMetadata(),
        DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
      }).query();
      const result = await setup({
        step: createMockNotebookStep({ query: emptyQuery }),
        searchItems: SEARCH_ITEMS,
        filterSearchByScope: true,
        applyQueryUpdates: true,
      });
      await userEvent.click(await screen.findByText("Browse all"));
      expect(
        await screen.findByRole("dialog", { name: "Pick your starting data" }),
      ).toBeInTheDocument();
      return result;
    };

    const searchInModal = async (text: string) => {
      await userEvent.type(await screen.findByPlaceholderText("Search…"), text);
      await screen.findByText(`Search results for "${text}"`);
    };

    const pickSearchResult = async (name: string) => {
      const results = await screen.findAllByTestId("result-item");
      const result = results.find((item) => within(item).queryByText(name));
      await userEvent.click(within(checkNotNull(result)).getByText(name));
    };

    const expectPickedSource = async (
      card: Card,
      getNextQuery: () => Lib.Query,
    ) => {
      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: "Pick your starting data" }),
        ).not.toBeInTheDocument(),
      );
      if (card.type === "metric") {
        // a metric is picked as its source table, aggregated by the metric
        await waitFor(() =>
          expect(Lib.toJsQuery(getNextQuery())).toMatchObject({
            stages: [
              {
                "source-table": ORDERS_ID,
                aggregation: [["metric", expect.anything(), card.id]],
              },
            ],
          }),
        );
      } else {
        expect(
          await within(await screen.findByTestId("data-step-cell")).findByText(
            card.name,
          ),
        ).toBeInTheDocument();
        expect(Lib.allSourceCardIds(getNextQuery())).toEqual([card.id]);
      }
    };

    it("should list metrics in Our analytics (metabase#66210)", async () => {
      await setupCardPicking();

      await userEvent.click(await screen.findByText("Our analytics"));

      expect(await screen.findByText(ROOT_METRIC.name)).toBeVisible();
      expect(screen.getByText(ROOT_QUESTION.name)).toBeVisible();
    });

    it.each([ROOT_QUESTION, ROOT_MODEL, ROOT_METRIC])(
      "should use the $type picked from the search of Our analytics as the source",
      async (card) => {
        const { getNextQuery } = await setupCardPicking();

        await userEvent.click(await screen.findByText("Our analytics"));
        await searchInModal("Root");
        expect(await screen.findAllByTestId("result-item")).toHaveLength(3);
        await pickSearchResult(card.name);

        await expectPickedSource(card, getNextQuery);
      },
    );

    it.each([ROOT_QUESTION, ROOT_MODEL, ROOT_METRIC, DASHBOARD_QUESTION])(
      "should use the $name picked from the search everywhere as the source",
      async (card) => {
        const { getNextQuery } = await setupCardPicking();

        await searchInModal("o");
        await userEvent.click(
          within(screen.getByTestId("search-scope-selector")).getByRole(
            "radio",
            { name: "Everywhere" },
          ),
        );
        await waitFor(async () =>
          expect(await screen.findAllByTestId("result-item")).toHaveLength(4),
        );
        await pickSearchResult(card.name);

        await expectPickedSource(card, getNextQuery);
        const searchCall = fetchMock.callHistory.lastCall("path:/api/search");
        const searchParams = new URL(checkNotNull(searchCall?.request?.url))
          .searchParams;
        expect(searchParams.get("collection")).toBeNull();
        expect(searchParams.get("include_dashboard_questions")).toBe("true");
      },
    );
  });

  describe("searching the data picker modal for questions, models and tables", () => {
    const ORDERS_COUNT_QUESTION = createMockCard({
      id: 21,
      name: "Orders, Count",
      type: "question",
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    });
    const ORDERS_MODEL = createMockCard({
      id: 22,
      name: "Orders Model",
      type: "model",
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    });
    const PEOPLE_QUESTION = createMockCard({
      id: 23,
      name: "People question",
      type: "question",
      dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    });
    const ROOT_CARDS = [PEOPLE_QUESTION, ORDERS_COUNT_QUESTION, ORDERS_MODEL];
    const SEARCH_ITEMS = [
      ...ROOT_CARDS.map((card) =>
        createMockSearchResult({
          id: card.id,
          name: card.name,
          model: card.type === "model" ? "dataset" : "card",
          database_id: SAMPLE_DB_ID,
          collection: createMockCollection(ROOT_COLLECTION),
        }),
      ),
      createMockSearchResult({
        id: ORDERS_ID,
        name: "Orders",
        model: "table",
        table_id: ORDERS_ID,
        database_id: SAMPLE_DB_ID,
        table_schema: "PUBLIC",
        database_name: "Sample Database",
      }),
    ];

    const getModal = () =>
      screen.getByRole("dialog", { name: "Pick your starting data" });
    const getLevel = (level: number) =>
      within(getModal()).getByTestId(`item-picker-level-${level}`);
    const getSearchCalls = () =>
      fetchMock.callHistory
        .calls("path:/api/search")
        .map((call) => new URL(call.url).searchParams.get("q")?.trim())
        .filter((q) => q != null);

    const setupSearch = async () => {
      ROOT_CARDS.forEach((card) => {
        setupCardEndpoints(card);
        const database = createSampleDatabase();
        setupCardQueryMetadataEndpoint(
          card,
          createMockCardQueryMetadata({
            databases: [database],
            tables: database.tables,
          }),
        );
      });
      setupRootCollectionItemsEndpoint({
        rootCollectionItems: ROOT_CARDS.map((card) =>
          createMockCollectionItem({
            id: card.id,
            name: card.name,
            model: card.type === "model" ? "dataset" : "card",
          }),
        ),
      });
      const emptyQuery = Question.create({
        metadata: createMockMetadata(),
        DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
      }).query();
      return setup({
        step: createMockNotebookStep({ query: emptyQuery }),
        searchItems: SEARCH_ITEMS,
        applyQueryUpdates: true,
      });
    };

    it("should send one search for input typed within the debounce, list matching questions, models and tables, and restore the browse view when the search is cleared", async () => {
      const { getNextQuery } = await setupSearch();

      await userEvent.click(await screen.findByText("Browse all"));
      expect(
        await screen.findByRole("dialog", { name: "Pick your starting data" }),
      ).toBeInTheDocument();
      expect(
        within(getLevel(0)).queryByText(/Search results for/),
      ).not.toBeInTheDocument();
      await userEvent.click(
        await within(getLevel(0)).findByText("Our analytics"),
      );

      const searchInput = screen.getByPlaceholderText("Search…");
      // Blank input is only skipped while it is debounced together with the
      // next keystrokes: on its own it sends a search (see the PR findings).
      await userEvent.type(searchInput, "  ");
      fireEvent.blur(searchInput);
      await userEvent.type(searchInput, "ord");

      expect(
        await within(getLevel(0)).findByText(/Search results for/),
      ).toBeVisible();
      const results = await screen.findAllByTestId("result-item");
      const resultNames = results.map((result) =>
        within(result)
          .getByText(/^(Orders|Orders, Count|Orders Model)\s*$/)
          .textContent?.trim(),
      );
      expect(resultNames).toEqual(
        expect.arrayContaining(["Orders, Count", "Orders Model", "Orders"]),
      );
      expect(resultNames).toHaveLength(3);
      expect(screen.queryByText(PEOPLE_QUESTION.name)).not.toBeInTheDocument();
      expect(getSearchCalls()).toEqual(["ord"]);

      await userEvent.clear(searchInput);
      await waitFor(() =>
        expect(
          within(getLevel(0)).queryByText(/Search results for/),
        ).not.toBeInTheDocument(),
      );
      expect(
        within(getLevel(0)).getByRole("link", { name: /Our analytics/ }),
      ).toHaveAttribute("data-active", "true");
      expect(
        await within(getLevel(1)).findByText(PEOPLE_QUESTION.name),
      ).toBeInTheDocument();
      expect(getSearchCalls()).toEqual(["ord"]);

      await userEvent.click(
        await within(getModal()).findByText(ORDERS_COUNT_QUESTION.name),
      );

      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: "Pick your starting data" }),
        ).not.toBeInTheDocument(),
      );
      expect(
        await within(await screen.findByTestId("data-step-cell")).findByText(
          ORDERS_COUNT_QUESTION.name,
        ),
      ).toBeInTheDocument();
      expect(Lib.allSourceCardIds(getNextQuery())).toEqual([
        ORDERS_COUNT_QUESTION.id,
      ]);
    });

    it("should reopen the modal at the picked question's collection, and switch the source to a table", async () => {
      const { getNextTableName, getNextQuery } = await setupSearch();

      await userEvent.click(await screen.findByText("Browse all"));
      await screen.findByRole("dialog", { name: "Pick your starting data" });
      await userEvent.click(
        await within(getModal()).findByText("Our analytics"),
      );
      await userEvent.click(
        await within(getModal()).findByText(ORDERS_MODEL.name),
      );
      expect(
        await within(await screen.findByTestId("data-step-cell")).findByText(
          ORDERS_MODEL.name,
        ),
      ).toBeInTheDocument();
      await waitFor(() =>
        expect(Lib.allSourceCardIds(getNextQuery())).toEqual([ORDERS_MODEL.id]),
      );

      await userEvent.click(
        within(screen.getByTestId("data-step-cell")).getByText(
          ORDERS_MODEL.name,
        ),
      );
      await userEvent.click(await screen.findByTestId("mini-picker-header"));
      await userEvent.click(await screen.findByText("Browse all"));
      await screen.findByRole("dialog", { name: "Pick your starting data" });

      await waitFor(() =>
        expect(
          within(getLevel(0)).getByRole("link", { name: /Our analytics/ }),
        ).toHaveAttribute("data-active", "true"),
      );
      expect(
        await within(getLevel(1)).findByText(ORDERS_COUNT_QUESTION.name),
      ).toBeInTheDocument();
      expect(
        within(getLevel(1)).getByRole("link", { name: /Orders Model/ }),
      ).toHaveAttribute("data-active", "true");

      await userEvent.click(within(getLevel(0)).getByText("Databases"));
      await userEvent.click(
        await within(getModal()).findByText("Sample Database"),
      );
      await userEvent.click(await within(getModal()).findByText("Products"));

      await waitFor(() => expect(getNextTableName()).toBe("Products"));
      expect(
        await within(await screen.findByTestId("data-step-cell")).findByText(
          "Products",
        ),
      ).toBeInTheDocument();
    });
  });

  it("should remove joins when changing a table", async () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          joins: [
            {
              source: { type: "table", id: PRODUCTS_ID },
              strategy: "left-join",
              conditions: [
                {
                  operator: "=",
                  left: { type: "column", name: "PRODUCT_ID" },
                  right: { type: "column", name: "ID" },
                },
              ],
            },
          ],
        },
      ],
    });
    const { getNextQuery, getNextTableName } = await setup({
      step: createMockNotebookStep({ query }),
    });

    await userEvent.click(screen.getByText("Orders"));
    await userEvent.click(await screen.findByText("People"));

    expect(getNextTableName()).toBe("People");
    expect(Lib.joins(getNextQuery(), 0)).toHaveLength(0);
  });

  describe("fields selection", () => {
    it("should render with all columns selected", async () => {
      await setup();
      await userEvent.click(screen.getByLabelText("Pick columns"));

      expect(screen.getByLabelText("Select all")).toBeChecked();
      expect(screen.getByLabelText("ID")).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByLabelText("ID")).not.toHaveAttribute("aria-disabled");
      expect(screen.getByLabelText("Tax")).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByLabelText("Tax")).not.toHaveAttribute("aria-disabled");
    });

    it("should render with a single column selected", async () => {
      const query = createQueryWithFields(["ID"]);
      await setup({ step: createMockNotebookStep({ query }) });
      await userEvent.click(screen.getByLabelText("Pick columns"));

      expectElementToBePartiallyChecked(screen.getByLabelText("Select all"));
      expect(screen.getByLabelText("ID")).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByLabelText("ID")).toHaveAttribute(
        "aria-disabled",
        "true",
      );
      expect(screen.getByLabelText("Tax")).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(screen.getByLabelText("Tax")).not.toHaveAttribute("aria-disabled");
    });

    it("should render with multiple columns selected", async () => {
      const query = createQueryWithFields(["ID", "TOTAL"]);
      await setup({ step: createMockNotebookStep({ query }) });
      await userEvent.click(screen.getByLabelText("Pick columns"));

      expectElementToBePartiallyChecked(screen.getByLabelText("Select all"));
      expect(screen.getByLabelText("ID")).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByLabelText("ID")).not.toHaveAttribute("aria-disabled");
      expect(screen.getByLabelText("Tax")).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(screen.getByLabelText("Tax")).not.toHaveAttribute("aria-disabled");
      expect(screen.getByLabelText("Total")).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(screen.getByLabelText("Total")).not.toHaveAttribute(
        "aria-disabled",
      );
    });

    it("should allow selecting a column", async () => {
      const query = createQueryWithFields(["ID"]);
      const step = createMockNotebookStep({ query });
      const { getNextColumn } = await setup({ step });

      await userEvent.click(screen.getByLabelText("Pick columns"));
      await userEvent.click(screen.getByLabelText("Tax"));

      expect(getNextColumn("ID").selected).toBeTruthy();
      expect(getNextColumn("TAX").selected).toBeTruthy();
      expect(getNextColumn("TOTAL").selected).toBeFalsy();
    });

    it("should allow de-selecting a column", async () => {
      const { getNextColumn } = await setup();

      await userEvent.click(screen.getByLabelText("Pick columns"));
      await userEvent.click(screen.getByLabelText("Tax"));

      expect(getNextColumn("ID").selected).toBeTruthy();
      expect(getNextColumn("TAX").selected).toBeFalsy();
      expect(getNextColumn("TOTAL").selected).toBeTruthy();
    });

    it("should keep a custom column when de-selecting a table column (metabase#20229)", async () => {
      const baseQuery = Lib.createTestQuery(
        SAMPLE_PROVIDER,
        DEFAULT_TEST_QUERY,
      );
      const total = columnFinder(
        baseQuery,
        Lib.expressionableColumns(baseQuery, 0),
      )("ORDERS", "TOTAL");
      const query = Lib.expression(
        baseQuery,
        0,
        "Adjective",
        Lib.expressionClause("case", [
          Lib.expressionClause(">", [total, 100]),
          "expensive",
          "cheap",
        ]),
      );
      const step = createMockNotebookStep({ query });
      const { getNextQuery } = await setup({ step });

      await userEvent.click(screen.getByLabelText("Pick columns"));
      await userEvent.click(screen.getByLabelText("Tax"));

      const nextQuery = getNextQuery();
      const returnedColumnNames = Lib.returnedColumns(nextQuery, 0).map(
        (column) => Lib.displayInfo(nextQuery, 0, column).name,
      );
      expect(returnedColumnNames).toContain("Adjective");
      expect(returnedColumnNames).not.toContain("TAX");
    });

    it("should allow selecting all columns", async () => {
      const query = createQueryWithFields(["ID"]);
      const step = createMockNotebookStep({ query });
      const { getNextColumn } = await setup({ step });

      await userEvent.click(screen.getByLabelText("Pick columns"));
      await userEvent.click(screen.getByLabelText("Select all"));

      expect(getNextColumn("ID").selected).toBeTruthy();
      expect(getNextColumn("TAX").selected).toBeTruthy();
      expect(getNextColumn("TOTAL").selected).toBeTruthy();
    });

    it("should leave one column when de-selecting all columns", async () => {
      const { getNextQuery } = await setup();

      await userEvent.click(screen.getByLabelText("Pick columns"));
      await userEvent.click(screen.getByLabelText("Select all"));

      const nextQuery = getNextQuery();
      expect(Lib.fields(nextQuery, 0)).toHaveLength(1);
    });

    it("should keep the first column when de-selecting all, and let another column replace it", async () => {
      // The mock fields have no position, so the picker lists them by name and
      // "Created At" comes first (in the sample database it is "ID").
      const { getNextQuery } = await setup({ applyQueryUpdates: true });
      const getSelectedColumnNames = () => {
        const nextQuery = getNextQuery();
        return getColumnNames(
          nextQuery,
          0,
          Lib.fieldableColumns(nextQuery, 0).filter(
            (column) => Lib.displayInfo(nextQuery, 0, column).selected,
          ),
        );
      };

      await userEvent.click(screen.getByLabelText("Pick columns"));
      await userEvent.click(screen.getByLabelText("Select all"));
      expect(getSelectedColumnNames()).toEqual(["CREATED_AT"]);
      expect(screen.getByLabelText("Created At")).toHaveAttribute(
        "aria-disabled",
        "true",
      );

      await userEvent.click(screen.getByLabelText("Tax"));
      expect(screen.getByLabelText("Created At")).not.toHaveAttribute(
        "aria-disabled",
      );

      await userEvent.click(screen.getByLabelText("Created At"));
      expect(getSelectedColumnNames()).toEqual(["TAX"]);
      expect(screen.getByLabelText("Tax")).toHaveAttribute(
        "aria-disabled",
        "true",
      );

      await userEvent.hover(
        within(screen.getByLabelText("Product ID")).getByLabelText("More info"),
      );
      expect(
        await screen.findByText("The unique identifier of the product"),
      ).toBeInTheDocument();
    });

    describe("when searching", () => {
      afterEach(() => {
        jest.mocked(isTouchDevice).mockReturnValue(false);
      });

      const getSelectedColumnNames = (query: Lib.Query) =>
        getColumnNames(
          query,
          0,
          Lib.fieldableColumns(query, 0).filter(
            (column) => Lib.displayInfo(query, 0, column).selected,
          ),
        );

      const searchAndToggleAllMatches = async (searchText: string) => {
        await userEvent.click(screen.getByLabelText("Pick columns"));
        await userEvent.type(
          screen.getByLabelText("Search columns"),
          searchText,
        );
        await userEvent.click(screen.getByLabelText("Select all of these"));
      };

      it("should focus the search box when the picker opens", async () => {
        const query = createSampleTableQuery("PEOPLE");
        await setup({ step: createMockNotebookStep({ query }) });

        await userEvent.click(screen.getByLabelText("Pick columns"));

        await waitFor(() =>
          expect(screen.getByLabelText("Search columns")).toHaveFocus(),
        );
      });

      it("should focus the column list instead of the search box on touch devices", async () => {
        jest.mocked(isTouchDevice).mockReturnValue(true);
        const query = createSampleTableQuery("PEOPLE");
        await setup({ step: createMockNotebookStep({ query }) });

        await userEvent.click(screen.getByLabelText("Pick columns"));

        await waitFor(() =>
          expect(
            screen.getByRole("listbox", { name: "Columns" }),
          ).toHaveFocus(),
        );
      });

      it("should close the picker on Escape even with a search query", async () => {
        const query = createSampleTableQuery("PEOPLE");
        await setup({ step: createMockNotebookStep({ query }) });
        const trigger = screen.getByLabelText("Pick columns");

        await userEvent.click(trigger);
        await userEvent.type(screen.getByLabelText("Search columns"), "tude");
        await userEvent.keyboard("{Escape}");

        await waitFor(() =>
          expect(
            screen.queryByLabelText("Search columns"),
          ).not.toBeInTheDocument(),
        );
        await waitFor(() => expect(trigger).toHaveFocus());
      });

      it("should only select the matching columns", async () => {
        const query = createSampleTableQuery("PEOPLE", ["ID"]);
        const { getNextQuery } = await setup({
          step: createMockNotebookStep({ query }),
        });

        await searchAndToggleAllMatches("tude");

        expect(getSelectedColumnNames(getNextQuery())).toEqual([
          "ID",
          "LATITUDE",
          "LONGITUDE",
        ]);
      });

      it("should keep the first match selected when deselecting every selected column", async () => {
        const query = createSampleTableQuery("PEOPLE", [
          "LONGITUDE",
          "LATITUDE",
        ]);
        const { getNextQuery } = await setup({
          step: createMockNotebookStep({ query }),
        });

        await searchAndToggleAllMatches("tude");

        expect(getSelectedColumnNames(getNextQuery())).toEqual(["LATITUDE"]);
      });

      it("should drop the explicit fields once every column is selected", async () => {
        const columnNames = getSelectedColumnNames(
          createSampleTableQuery("PEOPLE"),
        ).filter((name) => name !== "LATITUDE");
        const query = createSampleTableQuery("PEOPLE", columnNames);
        const { getNextQuery } = await setup({
          step: createMockNotebookStep({ query }),
        });

        await searchAndToggleAllMatches("tude");

        expect(Lib.fields(getNextQuery(), 0)).toHaveLength(0);
      });
    });

    it("should not display fields picker in read-only mode", async () => {
      await setup({ readOnly: true });
      expect(screen.queryByLabelText("Pick columns")).not.toBeInTheDocument();
    });

    it("should not display fields picker until a table is selected", async () => {
      await setupEmptyQuery();
      expect(screen.queryByLabelText("Pick columns")).not.toBeInTheDocument();
    });

    it("should not display fields picker if a query has aggregations", async () => {
      const query = createQueryWithAggregation();
      const step = createMockNotebookStep({ query });
      await setup({ step });

      expect(screen.queryByLabelText("Pick columns")).not.toBeInTheDocument();
    });

    it("should not display fields picker if a query has breakouts", async () => {
      const query = createQueryWithBreakout();
      const step = createMockNotebookStep({ query });
      await setup({ step });

      expect(screen.queryByLabelText("Pick columns")).not.toBeInTheDocument();
    });
  });

  describe("personal collections", () => {
    const PERSONAL_QUESTION_NAME = "Personal question";

    const setupPersonalCollection = (opts: SetupOpts = {}) =>
      setup({
        step: createMockNotebookStep({
          query: Question.create({
            metadata: createMockMetadata(),
            DEPRECATED_RAW_MBQL_databaseId: SAMPLE_DB_ID,
          }).query(),
        }),
        recentItems: [
          createMockRecentCollectionItem({
            id: 50,
            name: PERSONAL_QUESTION_NAME,
            database_id: SAMPLE_DB_ID,
            parent_collection: {
              id: 7,
              name: "Test User's Personal Collection",
            },
          }),
        ],
        ...opts,
      });

    const searchInlineAndBrowseAll = async () => {
      await userEvent.type(
        await screen.findByPlaceholderText(/search for tables and more/i),
        "accounts",
      );
      await waitFor(() =>
        expect(getLastSearchParams().get("context")).toBe("data-picker"),
      );
      const inlineFilter = getLastSearchParams().get(
        "filter_items_in_personal_collection",
      );

      await userEvent.click(await screen.findByText("Browse all"));
      expect(
        await screen.findByRole("dialog", { name: "Pick your starting data" }),
      ).toBeInTheDocument();

      return { inlineFilter };
    };

    const searchModal = async () => {
      await typeSearchText("orders");
      expect(getLastSearchParams().get("context")).toBe("entity-picker");
      return getLastSearchParams().get("filter_items_in_personal_collection");
    };

    it("should offer current user's personal collection items and recent items by default", async () => {
      await setupPersonalCollection();

      const { inlineFilter } = await searchInlineAndBrowseAll();
      expect(inlineFilter).toBe("exclude-others");

      await userEvent.click(await screen.findByText(/Recent items/));
      expect(await screen.findByText(PERSONAL_QUESTION_NAME)).toBeVisible();

      expect(await searchModal()).toBe("exclude-others");
    });

    it("should not offer personal collection items or recent items when notebook hides personal collections", async () => {
      await setupPersonalCollection({
        dataPickerOptions: { hasPersonalCollections: false },
      });

      const { inlineFilter } = await searchInlineAndBrowseAll();
      expect(inlineFilter).toBe("exclude");

      expect(await screen.findByText("Our analytics")).toBeVisible();
      expect(screen.queryByText(/Recent items/)).not.toBeInTheDocument();
      expect(
        screen.queryByText(PERSONAL_QUESTION_NAME),
      ).not.toBeInTheDocument();

      expect(await searchModal()).toBe("exclude");
    });
  });

  describe("link to data source", () => {
    afterEach(() => {
      if (jest.isMockFunction(window.open)) {
        jest.mocked(window.open).mockRestore();
      }
    });

    it("should show the tooltip on hover", async () => {
      await setup();

      await userEvent.hover(screen.getByText("Orders"));
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        `${METAKEY}+click to open in new tab`,
      );
    });

    it("should show a search input when no data is selected", async () => {
      await setupEmptyQuery();

      expect(
        await screen.findByPlaceholderText(/search for tables and more/i),
      ).toBeInTheDocument();
    });

    it("should exclude other users' personal collections from the inline data-source search", async () => {
      await setupEmptyQuery();

      await userEvent.type(
        await screen.findByPlaceholderText(/search for tables and more/i),
        "accounts",
      );

      await waitFor(() => {
        expect(fetchMock.callHistory.lastCall("path:/api/search")).toBeTruthy();
      });

      const call = fetchMock.callHistory.lastCall("path:/api/search");
      const url = new URL(checkNotNull(call?.request?.url));
      expect(url.searchParams.get("context")).toBe("data-picker");
      expect(url.searchParams.get("filter_items_in_personal_collection")).toBe(
        "exclude-others",
      );
    });

    it("meta click should open the data source in a new window", async () => {
      const { mockWindowOpen } = await setup();

      const dataSource = screen.getByText("Orders");
      fireEvent.click(dataSource, { metaKey: true });

      expect(mockWindowOpen).toHaveBeenCalledTimes(1);
      mockWindowOpen.mockClear();
    });

    it("ctrl click should open the data source in a new window", async () => {
      const { mockWindowOpen } = await setup();

      const dataSource = screen.getByText("Orders");
      fireEvent.click(dataSource, { ctrlKey: true });

      expect(mockWindowOpen).toHaveBeenCalledTimes(1);
      mockWindowOpen.mockClear();
    });

    it("middle click should open the data source in a new window", async () => {
      const { mockWindowOpen } = await setup();

      const dataSource = screen.getByText("Orders");
      const middleClick = new MouseEvent("auxclick", {
        bubbles: true,
        button: 1,
      });

      fireEvent(dataSource, middleClick);

      expect(mockWindowOpen).toHaveBeenCalledTimes(1);
      mockWindowOpen.mockClear();
    });

    it.each<{ title: string; card: Card; url: string }>([
      {
        title: "a saved question",
        card: createMockCard({
          id: 10,
          name: "Orders, Count",
          type: "question",
          dataset_query: Lib.createTestJsQuery(
            SAMPLE_PROVIDER,
            DEFAULT_TEST_QUERY,
          ),
        }),
        url: "/question/10-orders-count",
      },
      {
        title: "a native question",
        card: createNativeCard({ id: 11, name: "Native source" }),
        url: "/question/11-native-source",
      },
      {
        title: "an archived question",
        card: createMockCard({
          id: 12,
          name: "Orders, Count",
          type: "question",
          archived: true,
          dataset_query: Lib.createTestJsQuery(
            SAMPLE_PROVIDER,
            DEFAULT_TEST_QUERY,
          ),
        }),
        url: "/question/12-orders-count",
      },
      {
        // the link uses the /question path for models too: the query builder
        // redirects a model opened at /question/:id to /model/:id
        title: "a model",
        card: createMockCard({
          id: 13,
          name: "Orders Model",
          type: "model",
          dataset_query: Lib.createTestJsQuery(
            SAMPLE_PROVIDER,
            DEFAULT_TEST_QUERY,
          ),
        }),
        url: "/question/13-orders-model",
      },
      {
        title: "a native model",
        card: createNativeCard({ id: 14, name: "Native model", type: "model" }),
        url: "/question/14-native-model",
      },
    ])(
      "meta click should open $title source at its URL",
      async ({ card, url }) => {
        const { mockWindowOpen } = await setup({
          step: createMockNotebookStep({ query: createCardQuery(card) }),
        });

        fireEvent.click(screen.getByText(checkNotNull(card.name)), {
          metaKey: true,
        });

        expect(mockWindowOpen).toHaveBeenCalledTimes(1);
        expect(mockWindowOpen).toHaveBeenCalledWith(url, "_blank");
        expect(screen.queryByTestId("mini-picker")).not.toBeInTheDocument();
        mockWindowOpen.mockClear();
      },
    );

    it("meta click should open a table source at its URL", async () => {
      const { mockWindowOpen } = await setup({
        step: createMockNotebookStep({
          query: Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [{ source: { type: "table", id: REVIEWS_ID } }],
          }),
        }),
      });

      fireEvent.click(screen.getByText("Reviews"), { metaKey: true });

      expect(mockWindowOpen).toHaveBeenCalledTimes(1);
      expect(mockWindowOpen).toHaveBeenCalledWith(
        `/table/${REVIEWS_ID}-reviews`,
        "_blank",
      );
      expect(screen.queryByTestId("mini-picker")).not.toBeInTheDocument();
      mockWindowOpen.mockClear();
    });

    it("regular click should open the mini picker", async () => {
      const { mockWindowOpen } = await setup();

      const dataSource = screen.getByText("Orders");

      fireEvent.click(dataSource);

      expect(await screen.findByTestId("mini-picker")).toBeInTheDocument();
      expect(mockWindowOpen).not.toHaveBeenCalled();
    });
  });

  describe("metrics", () => {
    it("should hide metrics from the mini picker", async () => {
      const step = createMockNotebookStep({
        question: DEFAULT_QUESTION.setType("metric"),
      });
      const existingMetric = createMockSearchResult({
        name: "Existing metric",
        model: "metric",
      });
      await setup({ step, searchItems: [existingMetric] });

      await userEvent.click(screen.getByText("Orders"));
      await userEvent.type(
        screen.getByPlaceholderText(/search for tables and more/i),
        "Existing metric",
      );

      expect(screen.queryByText("Existing metric")).not.toBeInTheDocument();
    });

    it("should automatically aggregate by count for metrics", async () => {
      const step = createMockNotebookStep({
        question: DEFAULT_QUESTION.setType("metric"),
      });
      const { getNextQuery } = await setup({ step });

      await userEvent.click(screen.getByText("Orders"));
      await userEvent.click(await screen.findByText("Products"));

      const { stageIndex } = step;
      const nextQuery = getNextQuery();
      const nextAggregations = Lib.aggregations(nextQuery, stageIndex);
      expect(nextAggregations).toHaveLength(1);
      expect(
        Lib.displayInfo(nextQuery, stageIndex, nextAggregations[0]),
      ).toMatchObject({
        displayName: "Count",
      });
    });

    it("should not automatically aggregate by count for non-metrics", async () => {
      const step = createMockNotebookStep();
      const { getNextQuery } = await setup({ step });

      await userEvent.click(screen.getByText("Orders"));
      await userEvent.click(await screen.findByText("Products"));

      const { stageIndex } = step;
      const nextQuery = getNextQuery();
      const nextAggregations = Lib.aggregations(nextQuery, stageIndex);
      expect(nextAggregations).toHaveLength(0);
    });
  });
});

function expectElementToBePartiallyChecked(element: HTMLElement) {
  expect(element).toHaveAttribute("aria-checked", "mixed");
}

function getPickerItem(modal: HTMLElement, level: number, name: string) {
  const levelElement = within(modal).getByTestId(`item-picker-level-${level}`);
  return checkNotNull(within(levelElement).getByText(name).closest("a"));
}
