import _userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useEffect, useMemo, useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import {
  setupCardEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupDatabasesEndpoints,
  setupGetCardEndpoint,
  setupRecentViewsAndSelectionsEndpoints,
  setupSearchEndpoints,
  setupTableQueryMetadataEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { useMetadataProvider } from "metabase/metadata-store";
import { METAKEY } from "metabase/utils/browser";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  columnFinder,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  Card,
  CollectionItem,
  RecentItem,
  Table,
  TableId,
  TestColumnWithBinningSpec,
  TestExpressionSpec,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockField,
  createMockRecentCollectionItem,
  createMockTable,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  PEOPLE_ID,
  PRODUCTS_ID,
  REVIEWS_ID,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { createMockNotebookStep, getColumnNames } from "../../test-utils";
import type { NotebookStep } from "../../types";
import { NotebookProvider } from "../Notebook/context";

import { getDefaultJoinStrategy } from "./JoinDraft/utils";
import { JoinStep } from "./JoinStep";

jest.mock("../ClauseStep/ClausePopover.module.css", () => ({
  dropdownContent: "dropdownContent",
}));

const SAMPLE_DATABASE = createSampleDatabase();
const ANOTHER_DATABASE_ID = 2;
const ANOTHER_DATABASE_TABLE_ID = 100;
const ANOTHER_DATABASE = createMockDatabase({
  id: ANOTHER_DATABASE_ID,
  name: "Another Database",
  tables: [
    createMockTable({
      id: ANOTHER_DATABASE_TABLE_ID,
      db_id: ANOTHER_DATABASE_ID,
      name: "ACCOUNTS",
      display_name: "Accounts",
      fields: [
        createMockField({
          id: 1000,
          table_id: ANOTHER_DATABASE_TABLE_ID,
          name: "ID",
          display_name: "ID",
          base_type: "type/BigInteger",
          effective_type: "type/BigInteger",
          semantic_type: "type/PK",
        }),
      ],
    }),
  ],
});
const DATABASES = [SAMPLE_DATABASE, ANOTHER_DATABASE];
const ORDERS_QUERY = Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
const MODEL = createMockCard({
  type: "model",
  name: "my cool model",
  dataset_query: ORDERS_QUERY,
});
const QUESTION = createMockCard({
  dataset_query: ORDERS_QUERY,
  id: 300,
  name: "other database question",
  database_id: ANOTHER_DATABASE.id,
});

const PEOPLE_QUESTION = createMockCard({
  id: 301,
  name: "People - Saved Question",
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: PEOPLE_ID } }],
  }),
});

const UNLOADED_PRODUCTS_QUESTION = createMockCard({
  id: 302,
  name: "Expensive Products",
  database_id: SAMPLE_DATABASE.id,
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
  }),
});

const ANOTHER_UNLOADED_PRODUCTS_QUESTION = createMockCard({
  id: 303,
  name: "Cheap Products",
  database_id: SAMPLE_DATABASE.id,
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
  }),
});

const UNLOADED_REVIEWS_QUESTION = createMockCard({
  id: 304,
  name: "Product Reviews",
  database_id: SAMPLE_DATABASE.id,
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: REVIEWS_ID } }],
  }),
});

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our Analytics",
});
const PERSONAL_COLLECTION = createMockCollection({ id: 1, name: "Personal" });

const STATE = createMockState({
  entities: createMockEntitiesState({
    databases: DATABASES,
    questions: [MODEL, QUESTION, PEOPLE_QUESTION],
  }),
});

const metadata = createMockMetadata({
  databases: DATABASES,
  questions: [MODEL, QUESTION, PEOPLE_QUESTION],
});

const provider = createMetadataProvider({ metadata });
const anotherDatabaseProvider = createMetadataProvider({
  databaseId: ANOTHER_DATABASE_ID,
  metadata,
});

const userEvent = _userEvent.setup();

function getJoinedQuery() {
  return Lib.createTestQuery(provider, {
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
                left: {
                  type: "column",
                  name: "PRODUCT_ID",
                },
                right: { type: "column", name: "ID" },
              },
            ],
          },
        ],
      },
    ],
  });
}

function getJoinedQueryWithCustomColumnAndFields() {
  const query = Lib.createTestQuery(provider, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name: "Net",
            value: {
              type: "operator",
              operator: "-",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "column", name: "TAX" },
              ],
            },
          },
        ],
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
  const findColumn = columnFinder(query, Lib.fieldableColumns(query, 0));
  return Lib.removeField(query, 0, findColumn("ORDERS", "TAX"));
}

function getPeopleThenProductsJoinedQuery() {
  return Lib.createTestQuery(provider, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        joins: [
          {
            source: { type: "table", id: PEOPLE_ID },
            strategy: "left-join",
            conditions: [
              {
                operator: "=",
                left: { type: "column", name: "USER_ID" },
                right: { type: "column", name: "ID" },
              },
            ],
          },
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
}

function changeFirstJoinTable(query: Lib.Query, tableId: TableId) {
  const [firstJoin] = Lib.joins(query, 0);
  const table = checkNotNull(Lib.tableOrCardMetadata(query, tableId));
  const newJoin = Lib.joinClause(
    table,
    Lib.suggestedJoinConditions(query, 0, table, 0),
    Lib.joinStrategy(firstJoin),
  );
  return Lib.replaceClause(query, 0, firstJoin, newJoin);
}

function getQueryWithMultipleJoins() {
  return Lib.createTestQuery(provider, {
    stages: [
      {
        source: { type: "table", id: PRODUCTS_ID },
        joins: [
          {
            source: { type: "card", id: MODEL.id },
            strategy: "left-join",
            conditions: [
              {
                operator: "=",
                left: { type: "column", name: "ID" },
                right: { type: "column", name: "PRODUCT_ID" },
              },
            ],
          },
          {
            source: { type: "card", id: PEOPLE_QUESTION.id },
            strategy: "right-join",
            conditions: [
              {
                operator: "=",
                left: { type: "column", name: "ID" },
                right: { type: "column", name: "ID" },
              },
            ],
          },
          {
            source: { type: "table", id: REVIEWS_ID },
            strategy: "inner-join",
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
  });
}

function getJoinedQueryWithCustomExpressions(
  left: TestColumnWithBinningSpec | TestExpressionSpec,
  right: TestColumnWithBinningSpec | TestExpressionSpec,
) {
  return Lib.createTestQuery(provider, {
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
                left,
                right,
              },
            ],
          },
        ],
      },
    ],
  });
}

function getJoinedQueryWithMultipleConditions() {
  return Lib.createTestQuery(provider, {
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
                left: {
                  type: "column",
                  name: "PRODUCT_ID",
                },
                right: { type: "column", name: "ID" },
              },
              {
                operator: "=",
                left: {
                  type: "column",
                  name: "CREATED_AT",
                },
                right: {
                  type: "column",
                  name: "CREATED_AT",
                },
              },
            ],
          },
        ],
      },
    ],
  });
}

function setup({
  step = createMockNotebookStep(),
  readOnly = false,
  recentItems = [],
  searchItems = [],
  rootCollectionItems = [],
}: {
  step?: NotebookStep;
  readOnly?: boolean;
  recentItems?: RecentItem[];
  searchItems?: CollectionItem[];
  rootCollectionItems?: CollectionItem[];
} = {}) {
  const updateQuery = jest.fn();
  const mockWindowOpen = jest.spyOn(window, "open").mockImplementation();

  setupDatabasesEndpoints(DATABASES);
  setupSearchEndpoints(searchItems);
  setupRecentViewsAndSelectionsEndpoints(recentItems, ["selections"]);
  setupCollectionByIdEndpoint({
    collections: [ROOT_COLLECTION, PERSONAL_COLLECTION],
  });
  setupCollectionItemsEndpoint({
    collection: ROOT_COLLECTION,
    collectionItems: rootCollectionItems,
  });
  setupCollectionItemsEndpoint({
    collection: PERSONAL_COLLECTION,
    collectionItems: [],
  });

  function Wrapper({ sourceQuery }: { sourceQuery: Lib.Query }) {
    const [query, setQuery] = useState(sourceQuery);
    const metadataProvider = useMetadataProvider(Lib.databaseID(query));
    const storeQuery = useMemo(
      () => Lib.fromJsQuery(metadataProvider, Lib.toJsQuery(query)),
      [metadataProvider, query],
    );

    useEffect(() => setQuery(sourceQuery), [sourceQuery]);

    const onChange = async (nextQuery: Lib.Query) => {
      setQuery(nextQuery);
      updateQuery(nextQuery);
    };

    return (
      <NotebookProvider>
        <JoinStep
          step={step}
          stageIndex={step.stageIndex}
          query={storeQuery}
          color="background_surface-brand-strong"
          isLastOpened={false}
          readOnly={readOnly}
          reportTimezone="UTC"
          updateQuery={onChange}
        />
      </NotebookProvider>
    );
  }

  const { rerender } = renderWithProviders(
    <Wrapper sourceQuery={step.query} />,
    {
      storeInitialState: STATE,
    },
  );

  function changeQuery(nextQuery: Lib.Query) {
    rerender(<Wrapper sourceQuery={nextQuery} />);
  }

  function getNextQuery(): Lib.Query {
    const [lastCall] = updateQuery.mock.calls.slice(-1);
    return lastCall[0];
  }

  function getRecentJoin() {
    const query = getNextQuery();
    const [join] = Lib.joins(query, step.stageIndex);

    const strategy = Lib.displayInfo(query, 0, Lib.joinStrategy(join));
    const fields = Lib.joinFields(join);

    const conditions = Lib.joinConditions(join).map((condition) => {
      const { operator, lhsExpression, rhsExpression } =
        Lib.joinConditionParts(condition);
      return {
        operator,
        lhsExpression: Lib.displayInfo(query, step.stageIndex, lhsExpression),
        rhsExpression: Lib.displayInfo(query, step.stageIndex, rhsExpression),
      };
    });

    return {
      query,
      join,
      strategy,
      conditions,
      fields,
    };
  }

  return { getRecentJoin, changeQuery, updateQuery, mockWindowOpen };
}

async function enterCustomExpression(expression: string) {
  const input = await screen.findByTestId("custom-expression-query-editor");
  await waitFor(() => expect(input).toHaveProperty("readOnly", false));
  await userEvent.clear(input);
  await userEvent.type(input, expression);
  await userEvent.tab();
}

async function submitCustomExpression() {
  const button = screen.getByRole("button", { name: /(Done|Update)/ });
  await waitFor(() => expect(button).toBeEnabled());
  await userEvent.click(button);
}

function setupDeferredCardEndpoints(card: Card) {
  const cardResponse = defer<Card>();
  setupGetCardEndpoint(card.id, () => cardResponse.promise);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({ cards: [card] }),
  );
  return { resolveCard: () => cardResponse.resolve(card) };
}

function createCardCollectionItem(card: Card) {
  return createMockCollectionItem({
    id: card.id,
    name: card.name,
    model: "card",
    database_id: SAMPLE_DATABASE.id,
  });
}

async function changeRhsTableToCard(card: Card) {
  const rhsTablePicker = screen.getByLabelText("Right table");
  await userEvent.click(within(rhsTablePicker).getByText("Products"));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Sample Database/ }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", { name: /Browse all/ }),
  );
  const modal = await screen.findByTestId("entity-picker-modal");
  await userEvent.click(await within(modal).findByText("Our analytics"));
  await userEvent.click(await within(modal).findByText(card.name));
  await waitFor(() =>
    expect(screen.queryByTestId("entity-picker-modal")).not.toBeInTheDocument(),
  );
}

describe("Notebook Editor > Join Step", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  afterAll(() => {
    // restore (not reset): resetAllMocks would leave the spied
    // `getBoundingClientRect` returning `undefined`, which crashes
    // floating-ui callbacks that fire after the tests finish.
    jest.restoreAllMocks();
  });

  it("should display a join correctly", () => {
    setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

    expect(screen.getByLabelText("Left table")).toHaveTextContent("Orders");
    expect(screen.getByLabelText("Right table")).toHaveTextContent("Products");
    expect(screen.getByLabelText("Left column")).toHaveTextContent(
      "Product ID",
    );
    expect(screen.getByLabelText("Right column")).toHaveTextContent("ID");
    expect(screen.getByLabelText("Change operator")).toHaveTextContent("=");
  });

  it("should open the source query database in RHS table picker", async () => {
    setup();

    await userEvent.click(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    );

    await waitForLoaderToBeRemoved();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );

    const modal = await screen.findByTestId("entity-picker-modal");

    expect(await within(modal).findByText("Products")).toBeInTheDocument();
    expect(await within(modal).findByText("People")).toBeInTheDocument();
    expect(await within(modal).findByText("Reviews")).toBeInTheDocument();
  });

  it("should not allow picking a right table from another database", async () => {
    setup();

    await userEvent.click(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    );

    await waitForLoaderToBeRemoved();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );

    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Databases"));

    expect(
      within(modal).queryByRole("link", {
        name: new RegExp(ANOTHER_DATABASE.name),
      }),
    ).toHaveAttribute("data-disabled", "true");
  });

  it("questions from another database should not appear in recents (Metabase#44974)", async () => {
    setup({
      readOnly: false,
      recentItems: [
        createMockRecentCollectionItem({
          model: "dataset",
          id: MODEL.id,
          database_id: SAMPLE_DATABASE.id,
          name: MODEL.name,
        }),
        createMockRecentCollectionItem({
          model: "card",
          id: QUESTION.id,
          database_id: ANOTHER_DATABASE.id,
          name: QUESTION.name,
        }),
      ],
      searchItems: [
        createMockCollectionItem({ ...MODEL, model: "dataset" }),
        createMockCollectionItem(QUESTION),
      ],
    });

    await userEvent.click(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    );

    await waitForLoaderToBeRemoved();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );

    const modal = await screen.findByTestId("entity-picker-modal");

    await userEvent.click(await within(modal).findByText(/Recent items/));

    expect(within(modal).queryByText(QUESTION.name)).not.toBeInTheDocument();
    expect(await within(modal).findByText(MODEL.name)).toBeInTheDocument();
  });

  it("should not list metrics in the right table picker (metabase#66210)", async () => {
    setup({
      rootCollectionItems: [
        createMockCollectionItem({
          id: 401,
          name: "66210 metric",
          model: "metric",
          database_id: SAMPLE_DATABASE.id,
        }),
        createMockCollectionItem({
          id: 402,
          name: "Orders question",
          model: "card",
          database_id: SAMPLE_DATABASE.id,
        }),
      ],
    });

    await userEvent.click(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    );
    await waitForLoaderToBeRemoved();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Our analytics"));

    expect(await within(modal).findByText("Orders question")).toBeVisible();
    expect(within(modal).queryByText("66210 metric")).not.toBeInTheDocument();

    const itemsRequests = fetchMock.callHistory.calls(
      "path:/api/collection/root/items",
    );
    expect(itemsRequests.length).toBeGreaterThan(0);
    itemsRequests.forEach((call) => {
      const models = new URL(call.url).searchParams.getAll("models");
      expect(models).toContain("card");
      expect(models).not.toContain("metric");
    });
  });

  it("should open the LHS column picker after right table is selected and the RHS picker after it", async () => {
    setup();

    await userEvent.click(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    );

    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Databases"));
    await userEvent.click(await within(modal).findByText(/sample database/i));
    await userEvent.click(await within(modal).findByText("Reviews"));

    const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");

    expect(within(lhsColumnPicker).getByText("Orders")).toBeInTheDocument();
    expect(within(lhsColumnPicker).getByText("Product ID")).toBeInTheDocument();
    expect(
      within(lhsColumnPicker).queryByText(/Review/i),
    ).not.toBeInTheDocument();

    await userEvent.click(within(lhsColumnPicker).getByText("Total"));

    const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");

    expect(within(rhsColumnPicker).getByText("Reviewer")).toBeInTheDocument();
    expect(within(rhsColumnPicker).getByText("Body")).toBeInTheDocument();
  });

  it("should allow to change the RHS table when there are suggested join conditions", async () => {
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({ query: getJoinedQuery() }),
    });

    const rhsTablePicker = screen.getByLabelText("Right table");
    const pickerButton = within(rhsTablePicker).getByText("Products");
    await userEvent.click(pickerButton);
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Sample Database/ }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );

    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("People"));

    const { conditions } = getRecentJoin();
    const [condition] = conditions;
    expect(conditions).toHaveLength(1);
    expect(condition.operator).toBe("=");
    expect(condition.lhsExpression.longDisplayName).toBe("User ID");
    expect(condition.rhsExpression.longDisplayName).toBe("People - User → ID");
  });

  it("should allow to change the RHS table when there are no suggested join conditions", async () => {
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({ query: getJoinedQuery() }),
    });

    const rhsTablePicker = screen.getByLabelText("Right table");
    const pickerButton = within(rhsTablePicker).getByText("Products");
    await userEvent.click(pickerButton);

    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Sample Database/ }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Reviews"));

    const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
    await userEvent.click(within(lhsColumnPicker).getByText("Total"));

    const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");
    await userEvent.click(within(rhsColumnPicker).getByText("ID"));

    const { conditions } = getRecentJoin();
    const [condition] = conditions;
    expect(conditions).toHaveLength(1);
    expect(condition.operator).toBe("=");
    expect(condition.lhsExpression.longDisplayName).toBe("Total");
    expect(condition.rhsExpression.longDisplayName).toBe("Reviews → ID");
  });

  it("should not add new join alias to LHS column when changing RHS table to saved question that is not loaded yet (metabase#86663)", async () => {
    setupCardEndpoints(UNLOADED_PRODUCTS_QUESTION);
    setupCardQueryMetadataEndpoint(
      UNLOADED_PRODUCTS_QUESTION,
      createMockCardQueryMetadata({ cards: [UNLOADED_PRODUCTS_QUESTION] }),
    );
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({ query: getJoinedQuery() }),
      rootCollectionItems: [
        createCardCollectionItem(UNLOADED_PRODUCTS_QUESTION),
      ],
    });

    await changeRhsTableToCard(UNLOADED_PRODUCTS_QUESTION);

    await waitFor(() => expect(getRecentJoin().conditions).toHaveLength(1));
    const [condition] = getRecentJoin().conditions;
    expect(condition.lhsExpression.longDisplayName).toBe("Product ID");
    expect(condition.rhsExpression.longDisplayName).toBe(
      "Expensive Products - Product → ID",
    );
  });

  it("should not add new join alias to LHS column in stage with custom column and fields when changing RHS table to saved question that is not loaded yet (metabase#86663)", async () => {
    setupCardEndpoints(UNLOADED_PRODUCTS_QUESTION);
    setupCardQueryMetadataEndpoint(
      UNLOADED_PRODUCTS_QUESTION,
      createMockCardQueryMetadata({ cards: [UNLOADED_PRODUCTS_QUESTION] }),
    );
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({
        query: getJoinedQueryWithCustomColumnAndFields(),
      }),
      rootCollectionItems: [
        createCardCollectionItem(UNLOADED_PRODUCTS_QUESTION),
      ],
    });

    await changeRhsTableToCard(UNLOADED_PRODUCTS_QUESTION);

    await waitFor(() => expect(getRecentJoin().conditions).toHaveLength(1));
    const [condition] = getRecentJoin().conditions;
    expect(condition.lhsExpression.longDisplayName).toBe("Product ID");
    expect(condition.rhsExpression.longDisplayName).toBe(
      "Expensive Products - Product → ID",
    );
  });

  it("should apply second RHS table pick when first pick finishes loading first", async () => {
    const firstCard = setupDeferredCardEndpoints(UNLOADED_PRODUCTS_QUESTION);
    const secondCard = setupDeferredCardEndpoints(
      ANOTHER_UNLOADED_PRODUCTS_QUESTION,
    );
    const { getRecentJoin, updateQuery } = setup({
      step: createMockNotebookStep({ query: getJoinedQuery() }),
      rootCollectionItems: [
        createCardCollectionItem(UNLOADED_PRODUCTS_QUESTION),
        createCardCollectionItem(ANOTHER_UNLOADED_PRODUCTS_QUESTION),
      ],
    });

    await changeRhsTableToCard(UNLOADED_PRODUCTS_QUESTION);
    await changeRhsTableToCard(ANOTHER_UNLOADED_PRODUCTS_QUESTION);
    expect(updateQuery).not.toHaveBeenCalled();

    firstCard.resolveCard();
    await waitFor(() => expect(updateQuery).toHaveBeenCalledTimes(1));
    expect(getRecentJoin().conditions[0].rhsExpression.longDisplayName).toBe(
      "Expensive Products - Product → ID",
    );

    secondCard.resolveCard();
    await waitFor(() => expect(updateQuery).toHaveBeenCalledTimes(2));
    const { conditions } = getRecentJoin();
    expect(conditions).toHaveLength(1);
    expect(conditions[0].lhsExpression.longDisplayName).toBe("Product ID");
    expect(conditions[0].rhsExpression.longDisplayName).toBe(
      "Cheap Products - Product → ID",
    );
  });

  it("should not suggest join conditions from earlier join changed while RHS table is loading", async () => {
    const card = setupDeferredCardEndpoints(UNLOADED_REVIEWS_QUESTION);
    const query = getPeopleThenProductsJoinedQuery();
    const { changeQuery, updateQuery } = setup({
      step: createMockNotebookStep({ query, itemIndex: 1 }),
      rootCollectionItems: [
        createCardCollectionItem(UNLOADED_REVIEWS_QUESTION),
      ],
    });

    await changeRhsTableToCard(UNLOADED_REVIEWS_QUESTION);
    changeQuery(changeFirstJoinTable(query, PRODUCTS_ID));
    card.resolveCard();

    await waitFor(() =>
      expect(screen.getByLabelText("Right table")).toHaveTextContent(
        UNLOADED_REVIEWS_QUESTION.name,
      ),
    );
    expect(updateQuery).not.toHaveBeenCalled();
    expect(await screen.findByTestId("lhs-column-picker")).toBeInTheDocument();
  });

  it("should not reuse alias of later join removed while RHS table is loading", async () => {
    const productsTable = checkNotNull(
      SAMPLE_DATABASE.tables?.find((table) => table.id === PRODUCTS_ID),
    );
    const productsTableResponse = defer<Table>();
    setupTableQueryMetadataEndpoint(productsTable, {
      response: () => productsTableResponse.promise,
    });
    const query = getPeopleThenProductsJoinedQuery();
    const { changeQuery, updateQuery, getRecentJoin } = setup({
      step: createMockNotebookStep({ query }),
    });

    const rhsTablePicker = screen.getByLabelText("Right table");
    await userEvent.click(within(rhsTablePicker).getByText("People"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Sample Database/ }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Products"));
    changeQuery(Lib.removeClause(query, 0, Lib.joins(query, 0)[1]));
    expect(updateQuery).not.toHaveBeenCalled();
    productsTableResponse.resolve({ ...productsTable, db: SAMPLE_DATABASE });

    await waitFor(() => expect(updateQuery).toHaveBeenCalledTimes(1));
    const { query: nextQuery, join } = getRecentJoin();
    expect(
      Lib.displayInfo(nextQuery, 0, Lib.joinedThing(nextQuery, join))
        .displayName,
    ).toBe("Products");
    const joinAliases = Lib.joins(nextQuery, 0).map(
      (stageJoin) => Lib.displayInfo(nextQuery, 0, stageJoin).name,
    );
    expect(joinAliases).toEqual([...new Set(joinAliases)]);
  });

  it("should highlight selected LHS column", async () => {
    setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

    await userEvent.click(screen.getByLabelText("Left column"));
    const popover = await screen.findByTestId("lhs-column-picker");

    expect(within(popover).getByLabelText("Product ID")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(within(popover).getByLabelText("ID")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("should highlight selected RHS column", async () => {
    setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

    await userEvent.click(screen.getByLabelText("Right column"));
    const popover = await screen.findByTestId("rhs-column-picker");

    expect(within(popover).getByLabelText("ID")).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(within(popover).getByLabelText("Category")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("should automatically open RHS table picker", async () => {
    setup();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Databases"));
    await userEvent.click(await screen.findByText(/Sample Database/));
    expect(await within(modal).findByText("Products")).toBeInTheDocument();
    expect(within(modal).getByText("People")).toBeInTheDocument();
    expect(within(modal).getByText("Reviews")).toBeInTheDocument();
    // There is no longer a button with a display value, but a textbox with no value until something is selected
    expect(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    ).toHaveDisplayValue("");
  });

  it("should apply a suggested condition when table is selected", async () => {
    const { getRecentJoin } = setup();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Databases"));
    await userEvent.click(await screen.findByText(/Sample Database/));
    await userEvent.click(await within(modal).findByText("Products"));

    expect(await screen.findByLabelText("Left column")).toHaveTextContent(
      "Product ID",
    );
    expect(screen.getByLabelText("Right column")).toHaveTextContent("ID");
    expect(screen.getByLabelText("Change operator")).toHaveTextContent("=");

    const { conditions } = getRecentJoin();
    const [condition] = conditions;
    expect(conditions).toHaveLength(1);
    expect(condition.operator).toBe("=");
    expect(condition.lhsExpression.longDisplayName).toBe("Product ID");
    expect(condition.rhsExpression.longDisplayName).toBe("Products → ID");
  });

  it("should change LHS column", async () => {
    const query = getJoinedQuery();
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({ query }),
    });

    await userEvent.click(screen.getByLabelText("Left column"));
    const popover = await screen.findByTestId("lhs-column-picker");
    await userEvent.click(within(popover).getByText("User ID"));

    const [condition] = getRecentJoin().conditions;
    expect(condition.lhsExpression.longDisplayName).toBe("User ID");
    expect(condition.rhsExpression.longDisplayName).toBe(
      "Products - User → ID",
    );
  });

  it("should change RHS column", async () => {
    const query = getJoinedQuery();
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({ query }),
    });

    await userEvent.click(screen.getByLabelText("Right column"));
    const popover = await screen.findByTestId("rhs-column-picker");
    await userEvent.click(within(popover).getByText("Price"));

    const [condition] = getRecentJoin().conditions;
    expect(condition.lhsExpression.longDisplayName).toBe("Product ID");
    expect(condition.rhsExpression.longDisplayName).toBe("Products → Price");
  });

  it("shouldn't allow removing an incomplete condition", async () => {
    setup();

    await userEvent.click(
      within(screen.getByLabelText("Right table")).getByRole("textbox"),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const modal = await screen.findByTestId("entity-picker-modal");
    await userEvent.click(await within(modal).findByText("Databases"));
    await userEvent.click(await screen.findByText(/Sample Database/));
    await userEvent.click(await within(modal).findByText("Reviews"));

    expect(screen.queryByLabelText("Remove condition")).not.toBeInTheDocument();
  });

  it("should display temporal unit for date-time columns", async () => {
    setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

    await userEvent.click(screen.getByLabelText("Left column"));
    const popover = await screen.findByTestId("lhs-column-picker");
    const numericColumn = within(popover).getByLabelText("Total");
    const dateTimeColumn = within(popover).getByLabelText("Created At");

    expect(
      within(dateTimeColumn).getByLabelText("Temporal bucket"),
    ).toBeInTheDocument();
    expect(
      within(numericColumn).queryByLabelText("Binning strategy"),
    ).not.toBeInTheDocument();
  });

  it("should handle join operator", async () => {
    const { getRecentJoin } = setup({
      step: createMockNotebookStep({ query: getJoinedQuery() }),
    });

    await userEvent.click(screen.getByLabelText("Change operator"));
    let popover = await screen.findByTestId("select-list");
    let equalsOperator = within(popover).getByLabelText("=");
    let notEqualsOperator = within(popover).getByLabelText("!=");

    expect(equalsOperator).toHaveAttribute("aria-selected", "true");
    expect(notEqualsOperator).toHaveAttribute("aria-selected", "false");

    await userEvent.click(notEqualsOperator);
    await waitFor(() =>
      expect(screen.queryByTestId("select-list")).not.toBeInTheDocument(),
    );

    await userEvent.click(screen.getByLabelText("Change operator"));
    popover = await screen.findByTestId("select-list");
    equalsOperator = within(popover).getByLabelText("=");
    notEqualsOperator = within(popover).getByLabelText("!=");

    expect(equalsOperator).toHaveAttribute("aria-selected", "false");
    expect(notEqualsOperator).toHaveAttribute("aria-selected", "true");

    const [condition] = getRecentJoin().conditions;
    expect(condition.operator).toBe("!=");
  });

  it("should reset the draft join condition state when the rhs table is changed", async () => {
    setup();
    const rhsTablePicker = screen.getByLabelText("Right table");
    await userEvent.click(within(rhsTablePicker).getByRole("textbox"));

    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const entityPickerModal = await screen.findByTestId("entity-picker-modal");
    await waitForLoaderToBeRemoved();
    await userEvent.click(
      await within(entityPickerModal).findByText("Databases"),
    );
    await userEvent.click(await screen.findByText(/Sample Database/));
    await userEvent.click(
      await within(entityPickerModal).findByText("Reviews"),
    );
    const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
    await userEvent.click(await within(lhsColumnPicker).findByText("ID"));
    const newRhsTablePicker = screen.getByLabelText("Right table");
    await userEvent.click(
      await within(newRhsTablePicker).findByText("Reviews"),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Sample Database/ }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Browse all/ }),
    );
    const newEntityPickerModal = await screen.findByTestId(
      "entity-picker-modal",
    );
    await waitForLoaderToBeRemoved();
    await userEvent.click(
      await within(newEntityPickerModal).findByText("Orders"),
    );
    const lhsColumn = screen.getByLabelText("Left column");
    expect(
      await within(lhsColumn).findByText("Pick a column…"),
    ).toBeInTheDocument();
    expect(within(lhsColumn).queryByText("ID")).not.toBeInTheDocument();
  });

  it.each([
    {
      description: "a table in the same database",
      sourceQuery: () =>
        Lib.createTestQuery(provider, {
          stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
        }),
      sourceTableName: "Products",
    },
    {
      description: "a table in another database",
      sourceQuery: () =>
        Lib.createTestQuery(anotherDatabaseProvider, {
          stages: [
            { source: { type: "table", id: ANOTHER_DATABASE_TABLE_ID } },
          ],
        }),
      sourceTableName: "Accounts",
    },
  ])(
    "should reset the draft join when the source changes to $description (metabase#42385, metabase#46675)",
    async ({ sourceQuery, sourceTableName }) => {
      const { changeQuery } = setup();
      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("textbox"),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Browse all/ }),
      );
      const modal = await screen.findByTestId("entity-picker-modal");
      await waitForLoaderToBeRemoved();
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));
      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(await within(lhsColumnPicker).findByText("ID"));

      expect(screen.getByLabelText("Right table")).toHaveTextContent("Reviews");
      expect(screen.getByTestId("new-join-condition")).toBeInTheDocument();

      changeQuery(sourceQuery());

      expect(await screen.findByLabelText("Left table")).toHaveTextContent(
        sourceTableName,
      );
      expect(screen.getByLabelText("Right table")).not.toHaveTextContent(
        "Reviews",
      );
      expect(
        screen.queryByTestId("new-join-condition"),
      ).not.toBeInTheDocument();
    },
  );

  describe("post-aggregation stage", () => {
    it("should show 'Previous results' for a LHS aggregation column (metabase#17968)", async () => {
      const query = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
            breakouts: [{ type: "column", name: "CREATED_AT" }],
          },
          {},
        ],
      });
      setup({ step: createMockNotebookStep({ query, stageIndex: 1 }) });

      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("textbox"),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Browse all/ }),
      );
      const modal = await screen.findByTestId("entity-picker-modal");
      await waitForLoaderToBeRemoved();
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Products"));
      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Count"));

      const lhsColumn = screen.getByLabelText("Left column");
      await waitFor(() => expect(lhsColumn).toHaveTextContent("Count"));
      expect(lhsColumn).toHaveTextContent("Previous results");
    });

    it("should suggest a condition from a previous-stage breakout on a joined column", async () => {
      const query = Lib.createTestQuery(provider, {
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
            aggregations: [{ type: "operator", operator: "count", args: [] }],
            breakouts: [{ type: "column", name: "ID", joinAlias: "Products" }],
          },
          {},
        ],
      });
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query, stageIndex: 1 }),
      });

      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("textbox"),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Browse all/ }),
      );
      const modal = await screen.findByTestId("entity-picker-modal");
      await waitForLoaderToBeRemoved();
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));

      const { conditions } = getRecentJoin();
      const [condition] = conditions;
      expect(conditions).toHaveLength(1);
      expect(condition.operator).toBe("=");
      expect(condition.lhsExpression.longDisplayName).toBe("Products → ID");
      expect(condition.rhsExpression.longDisplayName).toBe(
        "Reviews → Product ID",
      );
    });
    it.each([
      { title: "without a breakout", hasBreakout: false },
      { title: "with a breakout", hasBreakout: true },
    ])(
      "should join on a nested aggregation of the previous stage $title",
      async ({ hasBreakout }) => {
        const query = Lib.createTestQuery(provider, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [
                {
                  name: "Foo",
                  value: {
                    type: "operator",
                    operator: "min",
                    args: [{ type: "column", name: "SUBTOTAL" }],
                  },
                },
                {
                  name: "Bar",
                  value: {
                    type: "operator",
                    operator: "+",
                    args: [
                      { type: "column", name: "Foo" },
                      {
                        type: "operator",
                        operator: "avg",
                        args: [{ type: "column", name: "TAX" }],
                      },
                    ],
                  },
                },
              ],
              breakouts: hasBreakout
                ? [{ type: "column", name: "CREATED_AT", unit: "month" }]
                : [],
            },
            {},
          ],
        });
        const { getRecentJoin } = setup({
          step: createMockNotebookStep({ query, stageIndex: 1 }),
        });

        await userEvent.click(
          within(screen.getByLabelText("Right table")).getByRole("textbox"),
        );
        await userEvent.click(
          await screen.findByRole("menuitem", { name: /Browse all/ }),
        );
        const modal = await screen.findByTestId("entity-picker-modal");
        await waitForLoaderToBeRemoved();
        await userEvent.click(await within(modal).findByText("Databases"));
        await userEvent.click(await screen.findByText(/Sample Database/));
        await userEvent.click(await within(modal).findByText("Products"));

        const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
        await userEvent.click(within(lhsColumnPicker).getByText("Foo"));
        const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");
        await userEvent.click(within(rhsColumnPicker).getByText("Price"));

        await userEvent.click(await screen.findByLabelText("Pick columns"));
        const joinColumnsPicker = await screen.findByTestId(
          "join-columns-picker",
        );
        await userEvent.click(
          within(joinColumnsPicker).getByText("Select all"),
        );
        await userEvent.click(within(joinColumnsPicker).getByText("ID"));

        const { query: nextQuery, conditions, fields } = getRecentJoin();
        expect(conditions).toEqual([
          expect.objectContaining({
            operator: "=",
            lhsExpression: expect.objectContaining({
              name: "Foo",
              isFromPreviousStage: true,
            }),
            rhsExpression: expect.objectContaining({
              longDisplayName: "Products - Foo → Price",
            }),
          }),
        ]);
        if (!Array.isArray(fields)) {
          throw new Error("Expected a list of join columns");
        }
        const fieldNames = fields.map(
          (column) => Lib.displayInfo(nextQuery, 1, column).name,
        );
        expect(fieldNames).toEqual(["ID"]);
        const joinedColumnNames = Lib.returnedColumns(nextQuery, 1)
          .map((column) => Lib.displayInfo(nextQuery, 1, column))
          .filter((info) => info.isFromJoin)
          .map((info) => info.longDisplayName);
        expect(joinedColumnNames).toEqual(["Products - Foo → ID"]);
      },
    );
  });

  describe("join strategies", () => {
    it("should be able to change the join strategy for a new join clause", async () => {
      const { getRecentJoin } = setup();

      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("textbox"),
      );

      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Browse all/ }),
      );
      const lhsTableModal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(
        await within(lhsTableModal).findByText("Databases"),
      );
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(lhsTableModal).findByText("Reviews"));

      await userEvent.click(screen.getByLabelText("Change join type"));
      const strategyPopover = await screen.findByTestId("select-list");
      await userEvent.click(
        within(strategyPopover).getByLabelText("Right outer join"),
      );

      await userEvent.click(screen.getByLabelText("Left column"));
      const lhsColumnPopover = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPopover).getByText("ID"));

      const rhsColumnPopover = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsColumnPopover).getByText("ID"));

      const { strategy } = getRecentJoin();
      expect(strategy.shortName).toBe("right-join");
    });

    it("should be able to change the join strategy of an existing join clause", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      await userEvent.click(screen.getByLabelText("Change join type"));
      let popover = await screen.findByTestId("select-list");
      let leftJoin = within(popover).getByLabelText("Left outer join");
      let rightJoin = within(popover).getByLabelText("Right outer join");

      expect(leftJoin).toHaveAttribute("aria-selected", "true");
      expect(rightJoin).toHaveAttribute("aria-selected", "false");

      await userEvent.click(rightJoin);
      await waitFor(() =>
        expect(screen.queryByTestId("select-list")).not.toBeInTheDocument(),
      );

      await userEvent.click(screen.getByLabelText("Change join type"));
      popover = await screen.findByTestId("select-list");
      leftJoin = within(popover).getByLabelText("Left outer join");
      rightJoin = within(popover).getByLabelText("Right outer join");

      expect(leftJoin).toHaveAttribute("aria-selected", "false");
      expect(rightJoin).toHaveAttribute("aria-selected", "true");

      const { strategy } = getRecentJoin();
      expect(strategy.shortName).toBe("right-join");
    });

    it("should be able to change the join strategy of an existing join clause after removing the rhs table and selecting join conditions", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      await userEvent.click(screen.getByLabelText("Change join type"));
      const strategyPopover = await screen.findByTestId("select-list");
      await userEvent.click(
        within(strategyPopover).getByLabelText("Right outer join"),
      );

      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("button", {
          name: /Products/,
        }),
      );

      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Sample Database/ }),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Browse all/ }),
      );
      const lhsTableModal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(
        await within(lhsTableModal).findByText("Databases"),
      );
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(lhsTableModal).findByText("Reviews"));

      const lhsColumnPopover = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPopover).getByText("ID"));

      const rhsColumnPopover = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsColumnPopover).getByText("ID"));

      const { strategy } = getRecentJoin();
      expect(strategy.shortName).toBe("right-join");
    });
  });

  describe("join fields", () => {
    it("should be 'all' by default", async () => {
      const { getRecentJoin } = setup();

      await userEvent.click(await screen.findByText("Browse all"));
      const modal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Products"));

      await waitFor(() => {
        const { fields } = getRecentJoin();
        expect(fields).toBe("all");
      });
    });

    it("should select a few columns when adding a join", async () => {
      const { getRecentJoin } = setup();

      await userEvent.click(await screen.findByText("Browse all"));
      const modal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));

      await userEvent.click(await screen.findByLabelText("Pick columns"));
      const joinColumnsPicker = await screen.findByTestId(
        "join-columns-picker",
      );

      // Excluding a few columns
      await userEvent.click(within(joinColumnsPicker).getByText("Reviewer"));
      await userEvent.click(within(joinColumnsPicker).getByText("Product ID"));
      await userEvent.click(within(joinColumnsPicker).getByText("Created At"));

      // Bring Reviewer column back
      await userEvent.click(within(joinColumnsPicker).getByText("Reviewer"));

      await userEvent.click(screen.getByLabelText("Left column"));
      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Product ID"));
      await waitFor(() =>
        expect(screen.getByLabelText("Left column")).toHaveTextContent(
          "Product ID",
        ),
      );

      const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsColumnPicker).getByText("Rating"));

      const { query, fields } = getRecentJoin();
      // Unjustified type cast. FIXME
      const columns = fields as Lib.ColumnMetadata[];
      const reviewer = columns.find(
        (column) => Lib.displayInfo(query, 0, column).name === "REVIEWER",
      );
      const category = columns.find(
        (column) => Lib.displayInfo(query, 0, column).name === "PRODUCT_ID",
      );
      const price = columns.find(
        (column) => Lib.displayInfo(query, 0, column).name === "CREATED_AT",
      );
      expect(columns).not.toHaveLength(0);
      expect(reviewer).not.toBeUndefined();
      expect(category).toBeUndefined();
      expect(price).toBeUndefined();
    });

    it("should allow deselecting the last join column", async () => {
      setup();

      await userEvent.click(await screen.findByText("Browse all"));
      const modal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));
      await userEvent.click(await screen.findByLabelText("Pick columns"));
      const joinColumnsPicker = await screen.findByTestId(
        "join-columns-picker",
      );
      await userEvent.click(within(joinColumnsPicker).getByText("Select all"));
      expect(within(joinColumnsPicker).getByLabelText("ID")).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(
        within(joinColumnsPicker).getByLabelText("ID"),
      ).not.toHaveAttribute("aria-disabled");
      await userEvent.click(within(joinColumnsPicker).getByLabelText("ID"));
      expect(within(joinColumnsPicker).getByLabelText("ID")).toHaveAttribute(
        "aria-selected",
        "true",
      );
      expect(
        within(joinColumnsPicker).getByLabelText("ID"),
      ).not.toHaveAttribute("aria-disabled");

      await userEvent.click(within(joinColumnsPicker).getByLabelText("ID"));
      expect(within(joinColumnsPicker).getByLabelText("ID")).toHaveAttribute(
        "aria-selected",
        "false",
      );
      expect(
        within(joinColumnsPicker).getByLabelText("ID"),
      ).not.toHaveAttribute("aria-disabled");
    });

    it("should be able to select no columns when adding a new join", async () => {
      const { getRecentJoin } = setup();

      await userEvent.click(await screen.findByText("Browse all"));

      const modal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));

      await userEvent.click(await screen.findByLabelText("Pick columns"));
      const joinColumnsPicker = await screen.findByTestId(
        "join-columns-picker",
      );

      await userEvent.click(within(joinColumnsPicker).getByText("Select all"));

      await userEvent.click(screen.getByLabelText("Left column"));
      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Product ID"));
      await waitFor(() =>
        expect(screen.getByLabelText("Left column")).toHaveTextContent(
          "Product ID",
        ),
      );

      const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsColumnPicker).getByText("Rating"));

      const { fields } = getRecentJoin();
      expect(fields).toBe("none");
    });

    it("should select a few columns for an existing join", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      await userEvent.click(screen.getByLabelText("Pick columns"));
      const picker = await screen.findByTestId("join-columns-picker");

      // Excluding a few columns
      await userEvent.click(within(picker).getByText("Vendor"));
      await userEvent.click(within(picker).getByText("Price"));
      await userEvent.click(within(picker).getByText("Category"));

      // Bring Vendors column back
      await userEvent.click(within(picker).getByText("Vendor"));

      const { query, fields } = getRecentJoin();
      // Unjustified type cast. FIXME
      const columns = fields as Lib.ColumnMetadata[];
      const vendor = columns.find(
        (column) => Lib.displayInfo(query, 0, column).name === "VENDOR",
      );
      const category = columns.find(
        (column) => Lib.displayInfo(query, 0, column).name === "CATEGORY",
      );
      const price = columns.find(
        (column) => Lib.displayInfo(query, 0, column).name === "PRICE",
      );
      expect(columns).not.toHaveLength(0);
      expect(vendor).not.toBeUndefined();
      expect(category).toBeUndefined();
      expect(price).toBeUndefined();
    });

    it("should be able to select no columns for an existing join", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      await userEvent.click(screen.getByLabelText("Pick columns"));
      const picker = await screen.findByTestId("join-columns-picker");
      await userEvent.click(within(picker).getByText("Select all"));

      const { fields } = getRecentJoin();
      expect(fields).toBe("none");
    });

    it("should only change the matching columns for an existing join when searching", async () => {
      const query = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            joins: [
              {
                source: { type: "table", id: PEOPLE_ID },
                strategy: "left-join",
                conditions: [
                  {
                    operator: "=",
                    left: {
                      type: "column",
                      name: "USER_ID",
                    },
                    right: { type: "column", name: "ID" },
                  },
                ],
              },
            ],
          },
        ],
      });
      const [join] = Lib.joins(query, 0);
      const peopleColumnNames = getColumnNames(
        query,
        0,
        Lib.joinableColumns(query, 0, join),
      );
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query }),
      });

      await userEvent.click(screen.getByLabelText("Pick columns"));
      const picker = await screen.findByTestId("join-columns-picker");
      await userEvent.type(
        within(picker).getByLabelText("Search columns"),
        "tude",
      );
      await userEvent.click(
        within(picker).getByLabelText("Select all of these"),
      );

      const { query: nextQuery, fields } = getRecentJoin();
      if (fields === "all" || fields === "none") {
        throw new Error(`Expected an explicit column list, got "${fields}"`);
      }
      expect(getColumnNames(nextQuery, 0, fields)).toEqual(
        peopleColumnNames.filter(
          (name) => name !== "LATITUDE" && name !== "LONGITUDE",
        ),
      );
    });
  });

  describe("multiple conditions", () => {
    it("should display a join correctly", () => {
      setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithMultipleConditions(),
        }),
      });

      expect(screen.getByLabelText("Left table")).toHaveTextContent("Orders");
      expect(screen.getByLabelText("Right table")).toHaveTextContent(
        "Products",
      );

      const firstCondition = screen.getByTestId("join-condition-0");
      const secondCondition = screen.getByTestId("join-condition-1");

      expect(
        within(firstCondition).getByLabelText("Left column"),
      ).toHaveTextContent("Product ID");
      expect(
        within(firstCondition).getByLabelText("Right column"),
      ).toHaveTextContent("ID");
      expect(
        within(firstCondition).getByLabelText("Change operator"),
      ).toHaveTextContent("=");

      expect(
        within(secondCondition).getByLabelText("Left column"),
      ).toHaveTextContent("Created At");
      expect(
        within(secondCondition).getByLabelText("Right column"),
      ).toHaveTextContent("Created At");
      expect(
        within(secondCondition).getByLabelText("Change operator"),
      ).toHaveTextContent("=");
    });

    it("shouldn't allow to add a new condition until the previous one is completed", async () => {
      setup();

      expect(screen.queryByLabelText("Add condition")).not.toBeInTheDocument();

      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("textbox"),
      );

      await userEvent.click(await screen.findByText("Browse all"));

      const modal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));

      expect(screen.queryByLabelText("Add condition")).not.toBeInTheDocument();

      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Product ID"));
      await waitFor(() =>
        expect(screen.getByLabelText("Left column")).toHaveTextContent(
          "Product ID",
        ),
      );

      expect(screen.queryByLabelText("Add condition")).not.toBeInTheDocument();

      const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsColumnPicker).getByText("Rating"));

      expect(screen.getByLabelText("Add condition")).toBeInTheDocument();
    });

    it("should add a new condition", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      await userEvent.click(screen.getByLabelText("Add condition"));
      const conditionContainer = screen.getByTestId("new-join-condition");

      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Created At"));
      await waitFor(() =>
        expect(
          within(conditionContainer).getByLabelText("Left column"),
        ).toHaveTextContent("Created At"),
      );

      const rhsColumnPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsColumnPicker).getByText("Created At"));

      const { conditions } = getRecentJoin();
      const [condition1, condition2] = conditions;

      expect(condition1.lhsExpression.longDisplayName).toBe("Product ID");
      expect(condition1.rhsExpression.longDisplayName).toBe("Products → ID");
      expect(condition2.lhsExpression.longDisplayName).toBe(
        "Created At: Month",
      );
      expect(condition2.rhsExpression.longDisplayName).toBe(
        "Products → Created At: Month",
      );
    });

    it("should remove an incomplete condition", async () => {
      setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

      await userEvent.click(screen.getByLabelText("Add condition"));
      let conditionContainer = screen.getByTestId("new-join-condition");

      await userEvent.click(
        within(conditionContainer).getByLabelText("Remove condition"),
      );

      expect(
        screen.queryByTestId("new-join-condition"),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByLabelText("Add condition"));
      conditionContainer = screen.getByTestId("new-join-condition");

      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Created At"));
      await waitFor(() =>
        expect(
          within(conditionContainer).getByLabelText("Left column"),
        ).toHaveTextContent("Created At"),
      );

      await userEvent.click(
        within(conditionContainer).getByLabelText("Remove condition"),
      );
      expect(
        screen.queryByTestId("new-join-condition"),
      ).not.toBeInTheDocument();
    });

    it("should not add an incomplete condition to the query (metabase#17710)", async () => {
      const { updateQuery } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      await userEvent.click(screen.getByLabelText("Add condition"));
      const conditionContainer = screen.getByTestId("new-join-condition");
      const lhsColumnPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsColumnPicker).getByText("Created At"));
      await waitFor(() =>
        expect(
          within(conditionContainer).getByLabelText("Left column"),
        ).toHaveTextContent("Created At"),
      );

      const completeCondition = screen.getByTestId("join-condition-0");
      expect(
        within(completeCondition).getByLabelText("Left column"),
      ).toHaveTextContent("Product ID");
      expect(
        within(completeCondition).getByLabelText("Right column"),
      ).toHaveTextContent("ID");
      expect(updateQuery).not.toHaveBeenCalled();
    });

    it("should remove a complete condition", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithMultipleConditions(),
        }),
      });

      let firstCondition = screen.getByTestId("join-condition-0");
      const secondCondition = screen.getByTestId("join-condition-1");

      expect(
        within(firstCondition).getByLabelText("Remove condition"),
      ).toBeInTheDocument();
      expect(
        within(secondCondition).getByLabelText("Remove condition"),
      ).toBeInTheDocument();

      await userEvent.click(
        within(secondCondition).getByLabelText("Remove condition"),
      );

      firstCondition = screen.getByTestId("join-condition-0");
      expect(
        within(firstCondition).getByLabelText("Left column"),
      ).toHaveTextContent("Product ID");
      expect(
        within(firstCondition).getByLabelText("Right column"),
      ).toHaveTextContent("ID");

      const { conditions } = getRecentJoin();
      const [condition] = conditions;
      expect(conditions).toHaveLength(1);
      expect(condition.lhsExpression.longDisplayName).toBe("Product ID");
      expect(condition.rhsExpression.longDisplayName).toBe("Products → ID");
    });

    it("shouldn't allow removing a single complete condition", async () => {
      setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

      expect(
        screen.queryByLabelText("Remove condition"),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByLabelText("Add condition"));

      const firstCondition = screen.getByTestId("join-condition-0");
      expect(
        within(firstCondition).queryByLabelText("Remove condition"),
      ).not.toBeInTheDocument();
    });
  });

  describe("temporal bucket sync", () => {
    async function selectColumnWithBucket(bucketName: string) {
      await userEvent.click(screen.getByLabelText("Temporal bucket"));
      await userEvent.click(screen.getByText("More…"));
      await userEvent.click(screen.getByText(bucketName));
    }

    it.each([
      {
        lhsBucketName: "Don't bin",
        rhsBucketName: "Don't bin",
        expectedColumnName: "Created At",
      },
      {
        lhsBucketName: "Year",
        rhsBucketName: "Don't bin",
        expectedColumnName: "Created At: Year",
      },
      {
        lhsBucketName: "Don't bin",
        rhsBucketName: "Quarter",
        expectedColumnName: "Created At: Quarter",
      },
      {
        lhsBucketName: "Year",
        rhsBucketName: "Month",
        expectedColumnName: "Created At: Year",
      },
    ])(
      "should set the temporal bucket for all columns in a new join condition equal to the first non-empty temporal bucket of the columns",
      async ({ lhsBucketName, rhsBucketName, expectedColumnName }) => {
        const { getRecentJoin } = setup({ step: createMockNotebookStep() });

        await userEvent.click(await screen.findByText("Browse all"));

        const pickerModal = await screen.findByTestId("entity-picker-modal");
        await userEvent.click(
          await within(pickerModal).findByText("Databases"),
        );
        await userEvent.click(await screen.findByText(/Sample Database/));
        await userEvent.click(await within(pickerModal).findByText("Reviews"));
        await selectColumnWithBucket(lhsBucketName);
        await selectColumnWithBucket(rhsBucketName);

        const { conditions } = getRecentJoin();
        const [condition] = conditions;
        expect(condition.lhsExpression.displayName).toBe(expectedColumnName);
        expect(condition.rhsExpression.displayName).toBe(expectedColumnName);
      },
    );

    it.each([
      {
        oldBucketName: "Don't bin",
        newLhsBucketName: "Don't bin",
        newRhsBucketName: undefined,
        expectedColumnName: "Created At",
      },
      {
        oldBucketName: "Don't bin",
        newLhsBucketName: undefined,
        newRhsBucketName: "Don't bin",
        expectedColumnName: "Created At",
      },
      {
        oldBucketName: "Don't bin",
        newLhsBucketName: "Year",
        newRhsBucketName: undefined,
        expectedColumnName: "Created At: Year",
      },
      {
        oldBucketName: "Don't bin",
        newLhsBucketName: undefined,
        newRhsBucketName: "Year",
        expectedColumnName: "Created At: Year",
      },
      {
        oldBucketName: "Month",
        newLhsBucketName: "Don't bin",
        newRhsBucketName: undefined,
        expectedColumnName: "Created At",
      },
      {
        oldBucketName: "Month",
        newLhsBucketName: undefined,
        newRhsBucketName: "Don't bin",
        expectedColumnName: "Created At",
      },
      {
        oldBucketName: "Month",
        newLhsBucketName: "Year",
        newRhsBucketName: undefined,
        expectedColumnName: "Created At: Year",
      },
      {
        oldBucketName: "Year",
        newLhsBucketName: undefined,
        newRhsBucketName: "Month",
        expectedColumnName: "Created At: Month",
      },
      {
        oldBucketName: "Month",
        newLhsBucketName: "Year",
        newRhsBucketName: "Quarter",
        expectedColumnName: "Created At: Quarter",
      },
    ])(
      "should set the temporal bucket for all columns in an existing join condition to the temporal bucket of the last selected column",
      async ({
        oldBucketName,
        newLhsBucketName,
        newRhsBucketName,
        expectedColumnName,
      }) => {
        const { getRecentJoin } = setup({ step: createMockNotebookStep() });

        await userEvent.click(await screen.findByText("Browse all"));

        const pickerModal = await screen.findByTestId("entity-picker-modal");
        await userEvent.click(
          await within(pickerModal).findByText("Databases"),
        );
        await userEvent.click(await screen.findByText(/Sample Database/));
        await userEvent.click(await within(pickerModal).findByText("Reviews"));
        await selectColumnWithBucket(oldBucketName);
        await selectColumnWithBucket(oldBucketName);

        if (newLhsBucketName) {
          await userEvent.click(screen.getByLabelText("Left column"));
          await selectColumnWithBucket(newLhsBucketName);
        }
        if (newRhsBucketName) {
          await userEvent.click(screen.getByLabelText("Right column"));
          await selectColumnWithBucket(newRhsBucketName);
        }

        const { conditions } = getRecentJoin();
        const [condition] = conditions;
        expect(condition.lhsExpression.displayName).toBe(expectedColumnName);
        expect(condition.rhsExpression.displayName).toBe(expectedColumnName);
      },
    );
    it("should scroll the column list inside the dropdown, not the dropdown itself, so the temporal bucket popover is not clipped in Safari (metabase#82029)", async () => {
      const { getRecentJoin } = setup({ step: createMockNotebookStep() });

      await userEvent.click(await screen.findByText("Browse all"));
      const pickerModal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(pickerModal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(pickerModal).findByText("Reviews"));
      await selectColumnWithBucket("Month");
      await selectColumnWithBucket("Month");

      await userEvent.click(screen.getByLabelText("Left column"));
      const columnPicker = await screen.findByTestId("lhs-column-picker");
      const dropdown = screen.getByRole("dialog");
      const content = within(dropdown).getByTestId("popover-content");
      expect(content).toHaveClass("dropdownContent");
      expect(within(content).getByTestId("lhs-column-picker")).toBe(
        columnPicker,
      );

      await userEvent.click(
        within(columnPicker).getByLabelText("Temporal bucket"),
      );
      expect(within(content).getByText("Year")).toBeInTheDocument();
      await userEvent.click(within(content).getByText("Year"));

      const [condition] = getRecentJoin().conditions;
      expect(condition.lhsExpression.displayName).toBe("Created At: Year");
      expect(condition.rhsExpression.displayName).toBe("Created At: Year");
    });
  });

  describe("expressions in conditions", () => {
    it("should allow to create a new join condition with custom expressions", async () => {
      const { getRecentJoin } = setup();
      await userEvent.click(
        within(screen.getByLabelText("Right table")).getByRole("textbox"),
      );
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Browse all/ }),
      );
      await waitForLoaderToBeRemoved();
      const modal = await screen.findByTestId("entity-picker-modal");
      await userEvent.click(await within(modal).findByText("Databases"));
      await userEvent.click(await screen.findByText(/Sample Database/));
      await userEvent.click(await within(modal).findByText("Reviews"));

      const lhsPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsPicker).getByText("Custom Expression"));
      await enterCustomExpression("[[Total] + [[Subtotal]");
      await submitCustomExpression();

      const rhsPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsPicker).getByText("Custom Expression"));
      await enterCustomExpression("[[ID] + [[Rating]");
      await submitCustomExpression();

      const [condition] = getRecentJoin().conditions;
      expect(condition.lhsExpression.longDisplayName).toBe("Total + Subtotal");
      expect(condition.rhsExpression.longDisplayName).toBe("ID + Rating");
    });

    it("should be able to update a LHS expression with a custom expression", async () => {
      const query = getJoinedQuery();
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query }),
      });

      await userEvent.click(screen.getByLabelText("Left column"));
      const lhsPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsPicker).getByText("Custom Expression"));
      await enterCustomExpression("[[Product ID] + 1");
      await submitCustomExpression();

      const [condition] = getRecentJoin().conditions;
      expect(condition.lhsExpression.longDisplayName).toBe("Product ID + 1");
    });

    it("should be able to update a RHS expression with a custom expression", async () => {
      const query = getJoinedQuery();
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query }),
      });

      await userEvent.click(screen.getByLabelText("Right column"));
      const rhsPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsPicker).getByText("Custom Expression"));
      await enterCustomExpression("[[Products → ID] + 1");
      await submitCustomExpression();

      const [condition] = getRecentJoin().conditions;
      expect(condition.rhsExpression.longDisplayName).toBe("ID + 1");
    });

    it("should update an existing join with custom expressions on both sides", async () => {
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithCustomExpressions(
            { type: "literal", value: 1 },
            { type: "literal", value: 1 },
          ),
        }),
      });

      await userEvent.click(screen.getByLabelText("Change operator"));
      await userEvent.click(
        within(await screen.findByTestId("select-list")).getByLabelText("!="),
      );
      await userEvent.click(screen.getByLabelText("Change join type"));
      await userEvent.click(
        within(await screen.findByTestId("select-list")).getByLabelText(
          "Inner join",
        ),
      );

      await userEvent.click(screen.getByLabelText("Left column"));
      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue("1");
      await enterCustomExpression("[[Product ID] + 1");
      await submitCustomExpression();

      await userEvent.click(screen.getByLabelText("Right column"));
      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue("1");
      await enterCustomExpression("[[Products → ID] + 1");
      await submitCustomExpression();

      const { strategy, conditions } = getRecentJoin();
      const [condition] = conditions;
      expect(strategy.shortName).toBe("inner-join");
      expect(conditions).toHaveLength(1);
      expect(condition.operator).toBe("!=");
      expect(condition.lhsExpression.longDisplayName).toBe("Product ID + 1");
      expect(condition.rhsExpression.longDisplayName).toBe("ID + 1");
    });

    it("should allow custom expressions referencing model columns on both sides", async () => {
      const query = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "card", id: MODEL.id },
            joins: [
              {
                source: { type: "card", id: MODEL.id },
                strategy: "left-join",
                conditions: [
                  {
                    operator: "=",
                    left: { type: "column", name: "ID" },
                    right: { type: "column", name: "ID" },
                  },
                ],
              },
            ],
          },
        ],
      });
      const { getRecentJoin } = setup({
        step: createMockNotebookStep({ query }),
      });

      await userEvent.click(screen.getByLabelText("Left column"));
      const lhsPicker = await screen.findByTestId("lhs-column-picker");
      await userEvent.click(within(lhsPicker).getByText("Custom Expression"));
      await enterCustomExpression("[[ID] + [[User ID]");
      await submitCustomExpression();

      await userEvent.click(screen.getByLabelText("Right column"));
      const rhsPicker = await screen.findByTestId("rhs-column-picker");
      await userEvent.click(within(rhsPicker).getByText("Custom Expression"));
      await enterCustomExpression(
        `[[${MODEL.name}_2 → ID] + [[${MODEL.name}_2 → Product ID]`,
      );
      await submitCustomExpression();

      const [condition] = getRecentJoin().conditions;
      expect(condition.lhsExpression.longDisplayName).toBe("ID + User ID");
      expect(condition.rhsExpression.longDisplayName).toBe(
        `${MODEL.name}_2 → ID + ${MODEL.name}_2 → Product ID`,
      );
    });

    it("should display a custom column used as a join column (metabase#18818)", () => {
      const queryWithExpression = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: REVIEWS_ID },
            expressions: [
              {
                name: "CC Rating",
                value: { type: "column", name: "RATING" },
              },
            ],
          },
        ],
      });
      const orders = checkNotNull(
        Lib.tableOrCardMetadata(queryWithExpression, ORDERS_ID),
      );
      const findLhsColumn = columnFinder(
        queryWithExpression,
        Lib.joinConditionLHSColumns(queryWithExpression, 0, orders),
      );
      const findRhsColumn = columnFinder(
        queryWithExpression,
        Lib.joinConditionRHSColumns(queryWithExpression, 0, orders),
      );
      const condition = Lib.joinConditionClause(
        "=",
        findLhsColumn(null, "CC Rating"),
        findRhsColumn("ORDERS", "QUANTITY"),
      );
      const query = Lib.join(
        queryWithExpression,
        0,
        Lib.joinClause(
          orders,
          [condition],
          getDefaultJoinStrategy(queryWithExpression, 0),
        ),
      );
      setup({ step: createMockNotebookStep({ query }) });

      expect(screen.getByLabelText("Left column")).toHaveTextContent(
        "CC Rating",
      );
      expect(screen.getByLabelText("Right column")).toHaveTextContent(
        "Quantity",
      );
    });

    it("should display the literal value for a LHS literal", () => {
      setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithCustomExpressions(
            {
              type: "literal",
              value: 10,
            },
            {
              type: "column",
              name: "ID",
            },
          ),
        }),
      });
      const lhsButton = screen.getByLabelText("Left column");
      const rhsButton = screen.getByLabelText("Right column");
      expect(lhsButton).toHaveTextContent("10");
      expect(rhsButton).toHaveTextContent("ID");
    });

    it("should display the literal for a RHS literal", () => {
      setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithCustomExpressions(
            { type: "column", name: "PRODUCT_ID" },
            { type: "literal", value: "abc" },
          ),
        }),
      });
      const lhsButton = screen.getByLabelText("Left column");
      const rhsButton = screen.getByLabelText("Right column");
      expect(lhsButton).toHaveTextContent("Product ID");
      expect(rhsButton).toHaveTextContent('"abc"');
    });

    it("should display 'Custom expression' for a LHS custom expression", () => {
      setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithCustomExpressions(
            {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "PRODUCT_ID" },
                { type: "literal", value: 1 },
              ],
            },
            { type: "column", name: "ID" },
          ),
        }),
      });
      const lhsButton = screen.getByLabelText("Left column");
      const rhsButton = screen.getByLabelText("Right column");
      expect(lhsButton).toHaveTextContent("Custom expression");
      expect(rhsButton).toHaveTextContent("ID");
    });

    it("should display 'Custom expression' for a RHS custom expression", () => {
      setup({
        step: createMockNotebookStep({
          query: getJoinedQueryWithCustomExpressions(
            {
              type: "column",
              name: "PRODUCT_ID",
            },
            {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "ID" },
                { type: "literal", value: 1 },
              ],
            },
          ),
        }),
      });
      const lhsButton = screen.getByLabelText("Left column");
      const rhsButton = screen.getByLabelText("Right column");
      expect(lhsButton).toHaveTextContent("Product ID");
      expect(rhsButton).toHaveTextContent("Custom expression");
    });
  });

  describe("read-only", () => {
    it("shouldn't allow changing the join type", () => {
      setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
        readOnly: true,
      });

      expect(screen.getByLabelText("Change join type")).toBeDisabled();
    });

    it("shouldn't allow changing the operator", () => {
      setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
        readOnly: true,
      });

      expect(screen.getByLabelText("Change operator")).toBeDisabled();
    });

    it("shouldn't allow changing the join fields", () => {
      setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
        readOnly: true,
      });

      expect(screen.queryByLabelText("Pick columns")).not.toBeInTheDocument();
    });

    it("shouldn't allow changing columns", () => {
      setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
        readOnly: true,
      });

      expect(screen.getByLabelText("Left column")).toBeDisabled();
      expect(screen.getByLabelText("Right column")).toBeDisabled();
    });

    it("shouldn't allow adding a new condition", () => {
      setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
        readOnly: true,
      });

      expect(screen.queryByLabelText("Add condition")).not.toBeInTheDocument();
    });

    it("shouldn't allow removing a condition", async () => {
      const query = getJoinedQueryWithMultipleConditions();
      setup({
        step: createMockNotebookStep({ query }),
        readOnly: true,
      });

      expect(
        screen.queryByLabelText("Remove condition"),
      ).not.toBeInTheDocument();
    });

    it("shouldn't open join data picker without joined table (metabase#76815)", () => {
      const missingTableProvider = createMetadataProvider({
        metadata: createMockMetadata({
          databases: [createSampleDatabase({ tables: [createOrdersTable()] })],
        }),
      });
      const query = Lib.fromJsQuery(
        missingTableProvider,
        Lib.toJsQuery(getJoinedQuery()),
      );
      setup({
        step: createMockNotebookStep({ query }),
        readOnly: true,
      });

      expect(screen.queryByTestId("mini-picker")).not.toBeInTheDocument();
    });
  });

  describe("link to data source", () => {
    afterEach(() => {
      if (jest.isMockFunction(window.open)) {
        jest.mocked(window.open).mockRestore();
      }
    });

    it("should show the tooltip on hover only for the actual data source (right table)", async () => {
      setup({ step: createMockNotebookStep({ query: getJoinedQuery() }) });

      await userEvent.hover(
        within(screen.getByLabelText("Left table")).getByText("Orders"),
      );
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();

      await userEvent.hover(
        within(screen.getByLabelText("Right table")).getByText("Products"),
      );
      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        `${METAKEY}+click to open in new tab`,
      );
    });

    it("should not show the tooltip when the right table data source is missing", async () => {
      setup();

      await userEvent.hover(screen.getByLabelText("Right table"));
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });

    it("meta click should open the right table data source in a new window", () => {
      const { mockWindowOpen } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      const lhsTable = within(screen.getByLabelText("Left table")).getByText(
        "Orders",
      );
      const rhsTable = within(screen.getByLabelText("Right table")).getByText(
        "Products",
      );

      fireEvent.click(lhsTable, { metaKey: true });
      expect(mockWindowOpen).not.toHaveBeenCalled();

      fireEvent.click(rhsTable, { metaKey: true });
      expect(mockWindowOpen).toHaveBeenCalledTimes(1);

      mockWindowOpen.mockClear();
    });

    it("ctrl click should open the right table data source in a new window", () => {
      const { mockWindowOpen } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      const rhsTable = within(screen.getByLabelText("Right table")).getByText(
        "Products",
      );

      fireEvent.click(rhsTable, { ctrlKey: true });
      expect(mockWindowOpen).toHaveBeenCalledTimes(1);

      mockWindowOpen.mockClear();
    });

    it("middle click should open the right table data source in a new window", () => {
      const { mockWindowOpen } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      const rhsTable = within(screen.getByLabelText("Right table")).getByText(
        "Products",
      );
      const middleClick = new MouseEvent("auxclick", {
        bubbles: true,
        button: 1,
      });

      fireEvent(rhsTable, middleClick);
      expect(mockWindowOpen).toHaveBeenCalledTimes(1);

      mockWindowOpen.mockClear();
    });

    it.each([
      {
        itemIndex: 0,
        title: "a joined model",
        name: MODEL.name,
        url: `/question/${MODEL.id}-my-cool-model`,
      },
      {
        itemIndex: 1,
        title: "a joined saved question",
        name: PEOPLE_QUESTION.name,
        url: `/question/${PEOPLE_QUESTION.id}-people-saved-question`,
      },
      {
        itemIndex: 2,
        title: "a joined table",
        name: "Reviews",
        url: `/table/${REVIEWS_ID}-reviews`,
      },
    ])(
      "meta click should open $title at its URL",
      ({ itemIndex, name, url }) => {
        const { mockWindowOpen } = setup({
          step: createMockNotebookStep({
            query: getQueryWithMultipleJoins(),
            itemIndex,
          }),
        });

        const rhsTable = screen.getByLabelText("Right table");
        expect(rhsTable).toHaveTextContent(name);
        fireEvent.click(within(rhsTable).getByText(name), { metaKey: true });

        expect(mockWindowOpen).toHaveBeenCalledTimes(1);
        expect(mockWindowOpen).toHaveBeenCalledWith(url, "_blank");
        expect(screen.queryByTestId("mini-picker")).not.toBeInTheDocument();
        mockWindowOpen.mockClear();
      },
    );

    it.each([
      { label: "Change join type", expected: /^Inner join$/ },
      { label: "Pick columns", expected: /→ Discount$/ },
      { label: "Left column", expected: /^Vendor$/ },
      { label: "Change operator", expected: /^>=$/ },
      { label: "Right column", expected: /→ Discount$/ },
    ])(
      "meta click on $label should open its popover",
      async ({ label, expected }) => {
        const { mockWindowOpen } = setup({
          step: createMockNotebookStep({ query: getQueryWithMultipleJoins() }),
        });

        expect(screen.queryByText(expected)).not.toBeInTheDocument();
        fireEvent.click(screen.getByLabelText(label), { metaKey: true });

        expect(
          await within(await screen.findByRole("dialog")).findByText(expected),
        ).toBeInTheDocument();
        expect(mockWindowOpen).not.toHaveBeenCalled();
      },
    );

    it("meta click on Add condition should add a new join condition", async () => {
      const { mockWindowOpen } = setup({
        step: createMockNotebookStep({ query: getQueryWithMultipleJoins() }),
      });

      expect(
        screen.queryByTestId("new-join-condition"),
      ).not.toBeInTheDocument();
      fireEvent.click(screen.getByLabelText("Add condition"), {
        metaKey: true,
      });

      expect(
        await screen.findByTestId("new-join-condition"),
      ).toBeInTheDocument();
      expect(mockWindowOpen).not.toHaveBeenCalled();
    });

    it("opening in new window does not affect unrelated join step elements", () => {
      const { mockWindowOpen } = setup({
        step: createMockNotebookStep({ query: getJoinedQuery() }),
      });

      const middleClick = new MouseEvent("auxclick", {
        bubbles: true,
        button: 1,
      });

      const lhsTable = within(screen.getByLabelText("Left table")).getByText(
        "Orders",
      );
      const lhsColumn = within(screen.getByLabelText("Left column")).getByText(
        "Product ID",
      );
      const rhsColumn = within(screen.getByLabelText("Right column")).getByText(
        "ID",
      );
      const operator = within(
        screen.getByLabelText("Change operator"),
      ).getByText("=");

      fireEvent.click(lhsTable, { metaKey: true });
      fireEvent.click(lhsColumn, { metaKey: true });
      fireEvent.click(rhsColumn, { metaKey: true });
      fireEvent.click(operator, { metaKey: true });

      fireEvent.click(lhsTable, { ctrlKey: true });
      fireEvent.click(lhsColumn, { ctrlKey: true });
      fireEvent.click(rhsColumn, { ctrlKey: true });
      fireEvent.click(operator, { ctrlKey: true });

      fireEvent(lhsTable, middleClick);
      fireEvent(lhsColumn, middleClick);
      fireEvent(rhsColumn, middleClick);
      fireEvent(operator, middleClick);

      expect(mockWindowOpen).not.toHaveBeenCalled();
    });
  });
});
