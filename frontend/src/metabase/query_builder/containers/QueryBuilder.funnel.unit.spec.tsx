import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";

import { focusBar, pickColumnAndOperator } from "__support__/filter-bar";
import {
  setupFieldValuesEndpoint,
  setupNativeQuerySnippetEndpoints,
} from "__support__/server-mocks";
import {
  act,
  createMockDOMRect,
  fireEvent,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  Dataset,
  DatasetColumn,
  RowValue,
  TestStageWithSourceSpec,
  UnsavedCard,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  PEOPLE_SOURCE_VALUES,
  PRODUCTS,
  PRODUCTS_ID,
  PRODUCT_CATEGORY_VALUES,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setup, waitForQueryToStart } from "./test-utils";

// The global mock of NativeQueryEditor has no run button. A native question
// runs with the real editor's button, as a user does.
jest.unmock("metabase/querying/components/NativeQueryEditor");

registerVisualizations();

function getRequestBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body));
}

/** Reads a nested value of a request body, or undefined when it is missing */
function getIn(value: unknown, path: (string | number)[]): unknown {
  return path.reduce<unknown>(
    (current, key) =>
      current != null && typeof current === "object" && key in current
        ? Reflect.get(current, key)
        : undefined,
    value,
  );
}

const getStage = (body: unknown, path: (string | number)[]) =>
  getIn(body, ["database"]) === SAMPLE_DB_ID
    ? getIn(body, ["stages", 0, ...path])
    : undefined;

function createNativeColumn(name: string, baseType: string): DatasetColumn {
  return createMockColumn({
    name,
    display_name: name,
    source: "native",
    base_type: baseType,
    effective_type: baseType,
    field_ref: ["field", name, { "base-type": baseType }],
  });
}

function createDataset(cols: DatasetColumn[], rows: RowValue[][]): Dataset {
  return createMockDataset({
    data: createMockDatasetData({ cols, rows }),
    row_count: rows.length,
  });
}

const EMPTY_DATASET = createDataset([], []);

const COUNT_COLUMN = createMockColumn({
  name: "count",
  display_name: "Count",
  source: "aggregation",
  base_type: "type/BigInteger",
  effective_type: "type/BigInteger",
  field_ref: ["aggregation", 0],
});

const SOURCE_COLUMN = createMockColumn({
  id: PEOPLE.SOURCE,
  table_id: PEOPLE_ID,
  name: "SOURCE",
  display_name: "Source",
  source: "breakout",
  base_type: "type/Text",
  effective_type: "type/Text",
  semantic_type: "type/Source",
  field_ref: ["field", PEOPLE.SOURCE, null],
});

const CATEGORY_COLUMN = createMockColumn({
  id: PRODUCTS.CATEGORY,
  table_id: PRODUCTS_ID,
  name: "CATEGORY",
  display_name: "Category",
  source: "breakout",
  base_type: "type/Text",
  effective_type: "type/Text",
  semantic_type: "type/Category",
  field_ref: ["field", PRODUCTS.CATEGORY, null],
});

const SUM_OF_PRICE_COLUMN = createMockColumn({
  name: "sum",
  display_name: "Sum of Price",
  source: "aggregation",
  base_type: "type/Float",
  effective_type: "type/Float",
  field_ref: ["aggregation", 1],
});

// the order the sample database returns them in
const SOURCE_ROWS: RowValue[][] = [
  ["Affiliate", 506],
  ["Facebook", 490],
  ["Google", 499],
  ["Organic", 505],
  ["Twitter", 500],
];

const CATEGORY_ROWS: RowValue[][] = [
  ["Doohickey", 42, 2185.89],
  ["Gadget", 53, 3019.2],
  ["Gizmo", 51, 2834.88],
  ["Widget", 54, 3109.31],
];

function isCountBy(body: unknown, tableId: number, fieldId: number) {
  return (
    getStage(body, ["source-table"]) === tableId &&
    getStage(body, ["aggregation", 0, 0]) === "count" &&
    getStage(body, ["breakout", "length"]) === 1 &&
    getStage(body, ["breakout", 0, 2]) === fieldId
  );
}

/** The filter of the request: `!=` on the field, or none */
function getExcludedValue(body: unknown, fieldId: number): unknown {
  const filters = getStage(body, ["filters"]);
  if (filters == null) {
    return null;
  }
  return getStage(body, ["filters", "length"]) === 1 &&
    getStage(body, ["filters", 0, 0]) === "!=" &&
    getStage(body, ["filters", 0, 2, 2]) === fieldId &&
    getStage(body, ["filters", 0, "length"]) === 4
    ? getStage(body, ["filters", 0, 3])
    : undefined;
}

/**
 * Answers a count of people by source. A `!=` filter on the source drops that
 * source. Any other query gets no rows.
 */
function respondToPeopleBySource(body: unknown): Dataset {
  if (!isCountBy(body, PEOPLE_ID, PEOPLE.SOURCE)) {
    return EMPTY_DATASET;
  }
  const excluded = getExcludedValue(body, PEOPLE.SOURCE);
  if (excluded === undefined) {
    return EMPTY_DATASET;
  }
  return createDataset(
    [SOURCE_COLUMN, COUNT_COLUMN],
    SOURCE_ROWS.filter(([source]) => source !== excluded),
  );
}

function respondToProductsByCategory(body: unknown): Dataset {
  if (
    !isCountBy(body, PRODUCTS_ID, PRODUCTS.CATEGORY) ||
    getStage(body, ["aggregation", "length"]) !== 2 ||
    getStage(body, ["aggregation", 1, 0]) !== "sum" ||
    getStage(body, ["aggregation", 1, 2, 2]) !== PRODUCTS.PRICE
  ) {
    return EMPTY_DATASET;
  }
  const excluded = getExcludedValue(body, PRODUCTS.CATEGORY);
  if (excluded === undefined) {
    return EMPTY_DATASET;
  }
  return createDataset(
    [CATEGORY_COLUMN, COUNT_COLUMN, SUM_OF_PRICE_COLUMN],
    CATEGORY_ROWS.filter(([category]) => category !== excluded),
  );
}

function createFunnelCard(stage: TestStageWithSourceSpec): UnsavedCard {
  return createMockUnsavedCard({
    display: "funnel",
    // as visitQuestionAdhoc does: an unlocked display is replaced by the QB's pick
    displayIsLocked: true,
    visualization_settings: {},
    dataset_query: Lib.toJsQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, { stages: [stage] }),
    ),
  });
}

const getDatasetCalls = () => fetchMock.callHistory.calls("dataset-post");

const getLastRequestBody = () =>
  getRequestBody(checkNotNull(getDatasetCalls().at(-1)));

interface SetupFunnelQuestionOpts {
  card: UnsavedCard;
  respond: (body: unknown) => Dataset;
}

/**
 * Opens an ad-hoc question and runs it, as visitQuestionAdhoc does. POST
 * /api/dataset answers with `respond`.
 */
async function setupFunnelQuestion({ card, respond }: SetupFunnelQuestionOpts) {
  const isNative =
    getIn(card.dataset_query, ["stages", 0, "lib/type"]) ===
    "mbql.stage/native";
  if (isNative) {
    // the real editor loads snippets for autocomplete
    setupNativeQuerySnippetEndpoints();
  }
  const result = await setup({
    card,
    // a filter runs the question again, as it does in the sample database
    database: createSampleDatabase({ auto_run_queries: true }),
    // keeps the display the card asks for, as a locked display in the URL does
    initialRoute: `/question#${serializeCardForUrl(card, { includeDisplayIsLocked: true })}`,
    waitForLoad: false,
  });
  fetchMock.modifyRoute("dataset-post", {
    response: (call: CallLog) => respond(getRequestBody(call)),
  });
  await waitForLoaderToBeRemoved();
  await waitForQueryToStart();
  if (isNative) {
    // an ad-hoc native question does not run on load
    const editor = await screen.findByTestId("native-query-editor-container");
    await userEvent.click(
      await within(editor).findByRole("button", { name: "Get Answer" }),
    );
  }
  await waitFor(() => expect(getDatasetCalls()).toHaveLength(1));
  await act(() => fetchMock.callHistory.flush(true));
  return result;
}

const getFunnelHeaders = () =>
  screen.queryAllByTestId("funnel-chart-header").map((el) => el.textContent);

const getRowList = () => screen.getByTestId("funnel-row-sort");

const getRowItems = () =>
  within(getRowList()).getAllByTestId(/^draggable-item-/);

const getRowNames = () => getRowItems().map((item) => item.textContent);

const getRowItem = (name: string) =>
  within(getRowList()).getByTestId(`draggable-item-${name}`);

async function openDataSettings() {
  await userEvent.click(screen.getByTestId("viz-settings-button"));
  const sidebar = await screen.findByTestId("chartsettings-sidebar");
  await userEvent.click(within(sidebar).getByRole("tab", { name: "Data" }));
  return sidebar;
}

const ITEM_HEIGHT = 40;

/**
 * jsdom has no layout. Gives every row item a rect from its position in the
 * list, so dnd-kit can find the item a dragged one crosses. The drag overlay's
 * copy of an item starts where that item is.
 */
function mockItemRects() {
  return jest
    .spyOn(Element.prototype, "getBoundingClientRect")
    .mockImplementation(function (this: Element) {
      const DEFAULT = createMockDOMRect({ width: 1000, height: 800 });
      if (!(this instanceof HTMLElement)) {
        return DEFAULT;
      }
      const isItem = this.dataset.testid?.startsWith("draggable-item-");
      const items = within(this).queryAllByTestId(/^draggable-item-/);
      // an item, or the sortable wrapper of a single item
      const item = isItem ? this : items.length === 1 ? items[0] : null;
      const list = screen.queryByTestId("funnel-row-sort");
      if (item == null || list == null) {
        return DEFAULT;
      }
      const testIds = within(list)
        .getAllByTestId(/^draggable-item-/)
        .map((item) => item.dataset.testid);
      const y = testIds.indexOf(item.dataset.testid) * ITEM_HEIGHT;
      return createMockDOMRect({
        x: 0,
        y,
        top: y,
        left: 0,
        width: 300,
        height: ITEM_HEIGHT,
        right: 300,
        bottom: y + ITEM_HEIGHT,
      });
    });
}

async function dragRow({ from, to }: { from: number; to: number }) {
  const items = getRowItems();
  const testId = items[from].dataset.testid ?? "";
  const startY = from * ITEM_HEIGHT + ITEM_HEIGHT / 2;
  // dnd-kit picks the item the dragged one overlaps most
  const endY = to * ITEM_HEIGHT + (ITEM_HEIGHT * 3) / 4;

  fireEvent.mouseDown(items[from], { button: 0, clientX: 10, clientY: startY });
  fireEvent.mouseMove(document, { clientX: 10, clientY: startY + 20 });
  fireEvent.mouseMove(document, { clientX: 10, clientY: endY });
  fireEvent.mouseUp(document, { clientX: 10, clientY: endY });
  // The drag overlay renders a copy of the item until its drop animation ends
  await waitFor(() => {
    expect(screen.getAllByTestId(testId)).toHaveLength(1);
  });
}

async function toggleRow(
  name: string,
  icon: "eye_outline" | "eye_crossed_out",
) {
  await userEvent.click(
    within(getRowItem(name)).getByLabelText(`${icon} icon`),
  );
}

async function addExcludeFilter(column: string, value: string) {
  const callCount = getDatasetCalls().length;
  await focusBar();
  await pickColumnAndOperator(column, "is not");
  await userEvent.click(await screen.findByRole("option", { name: value }));
  await userEvent.keyboard("{Enter}");
  await waitForRun(callCount);
}

const addLegacyExcludeFilter = async (column: string, value: string) => {
  const callCount = getDatasetCalls().length;
  await userEvent.click(
    within(screen.getByTestId("qb-header")).getByRole("button", {
      name: /Filter/,
    }),
  );
  const popover = await screen.findByRole("dialog");
  await userEvent.click(await within(popover).findByText(column));
  await userEvent.click(
    await within(popover).findByLabelText("Filter operator"),
  );
  await userEvent.click(
    within(await screen.findByRole("menu")).getByText("Is not"),
  );
  await userEvent.click(await within(popover).findByText(value));
  await userEvent.click(
    within(popover).getByRole("button", { name: "Apply filter" }),
  );
  await waitForRun(callCount);
};

async function waitForRun(callCount: number) {
  await waitFor(() =>
    expect(getDatasetCalls().length).toBeGreaterThan(callCount),
  );
  await act(() => fetchMock.callHistory.flush(true));
}

describe("QueryBuilder > funnel chart", () => {
  afterEach(() => {
    delete window.overrideIsWithinIframe;
    window.history.replaceState(null, "", "/");
    jest.restoreAllMocks();
  });

  it("should allow you to reorder and show/hide rows, and handle row items being filtered out and returned", async () => {
    setupFieldValuesEndpoint(PEOPLE_SOURCE_VALUES);
    await setupFunnelQuestion({
      card: createFunnelCard({
        source: { type: "table", id: PEOPLE_ID },
        aggregations: [{ type: "operator", operator: "count", args: [] }],
        breakouts: [{ type: "column", name: "SOURCE" }],
      }),
      respond: respondToPeopleBySource,
    });
    await waitFor(() =>
      expect(getFunnelHeaders()).toEqual([
        "Affiliate",
        "Facebook",
        "Google",
        "Organic",
        "Twitter",
      ]),
    );
    await openDataSettings();

    // the rows are shown
    expect(getRowNames()).toEqual([
      "Affiliate",
      "Facebook",
      "Google",
      "Organic",
      "Twitter",
    ]);

    // move the first row down 2
    mockItemRects();
    await dragRow({ from: 0, to: 2 });
    expect(getRowNames()).toEqual([
      "Facebook",
      "Google",
      "Affiliate",
      "Organic",
      "Twitter",
    ]);
    expect(getFunnelHeaders()).toEqual([
      "Facebook",
      "Google",
      "Affiliate",
      "Organic",
      "Twitter",
    ]);

    // toggle row visibility of the second row
    await toggleRow("Google", "eye_outline");
    expect(getFunnelHeaders()).toEqual([
      "Facebook",
      "Affiliate",
      "Organic",
      "Twitter",
    ]);
    await toggleRow("Google", "eye_crossed_out");
    expect(getFunnelHeaders()).toEqual([
      "Facebook",
      "Google",
      "Affiliate",
      "Organic",
      "Twitter",
    ]);

    // filter rows out and return them
    await toggleRow("Google", "eye_outline");
    await addExcludeFilter("Source", "Facebook");
    expect(getExcludedValue(getLastRequestBody(), PEOPLE.SOURCE)).toBe(
      "Facebook",
    );
    await waitFor(() =>
      expect(getFunnelHeaders()).toEqual(["Affiliate", "Organic", "Twitter"]),
    );
    expect(getRowNames()).toEqual([
      "Google",
      "Affiliate",
      "Organic",
      "Twitter",
    ]);
    // Google is still hidden: it can only be shown
    expect(
      within(getRowItem("Google")).queryByLabelText("eye_outline icon"),
    ).not.toBeInTheDocument();
    await toggleRow("Google", "eye_crossed_out");
    expect(getFunnelHeaders()).toEqual([
      "Google",
      "Affiliate",
      "Organic",
      "Twitter",
    ]);

    // remove the filter
    const callCount = getDatasetCalls().length;
    await userEvent.click(
      within(screen.getByTestId("qb-filters-panel")).getByLabelText(
        "Remove filter",
      ),
    );
    await waitForRun(callCount);
    expect(getExcludedValue(getLastRequestBody(), PEOPLE.SOURCE)).toBeNull();

    // re-added rows appear at the end of the list
    await waitFor(() =>
      expect(getRowNames()).toEqual([
        "Google",
        "Affiliate",
        "Organic",
        "Twitter",
        "Facebook",
      ]),
    );
    expect(getFunnelHeaders()).toEqual([
      "Google",
      "Affiliate",
      "Organic",
      "Twitter",
      "Facebook",
    ]);
  });

  it.each([
    {
      name: "filter bar",
      isEmbedding: false,
      addFilter: async () => {
        await userEvent.click(screen.getByTestId("filters-visibility-control"));
        await addExcludeFilter("Category", "Gadget");
      },
    },
    {
      name: "legacy filter picker in embedding",
      isEmbedding: true,
      addFilter: () => addLegacyExcludeFilter("Category", "Gadget"),
    },
  ])(
    "should not alter visualization type when applying filter on a QB question with the $name (metabase#17524-2)",
    async ({ isEmbedding, addFilter }) => {
      window.overrideIsWithinIframe = isEmbedding;
      setupFieldValuesEndpoint(PRODUCT_CATEGORY_VALUES);
      const card = createMockCard({
        id: 2,
        name: "Products funnel",
        display: "funnel",
        visualization_settings: {
          "funnel.metric": "count",
          "funnel.dimension": "CATEGORY",
        },
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [
              {
                source: { type: "table", id: PRODUCTS_ID },
                aggregations: [
                  { type: "operator", operator: "count", args: [] },
                  {
                    type: "operator",
                    operator: "sum",
                    args: [{ type: "column", name: "PRICE" }],
                  },
                ],
                breakouts: [{ type: "column", name: "CATEGORY" }],
              },
            ],
          }),
        ),
      });
      await setup({
        card,
        dataset: createDataset(
          [CATEGORY_COLUMN, COUNT_COLUMN, SUM_OF_PRICE_COLUMN],
          CATEGORY_ROWS,
        ),
        database: createSampleDatabase({ auto_run_queries: true }),
        syncWindowLocation: isEmbedding,
      });
      fetchMock.modifyRoute("dataset-post", {
        response: (call: CallLog) =>
          respondToProductsByCategory(getRequestBody(call)),
      });
      await waitFor(() =>
        expect(getFunnelHeaders()).toEqual([
          "Doohickey",
          "Gadget",
          "Gizmo",
          "Widget",
        ]),
      );

      await addFilter();
      expect(getExcludedValue(getLastRequestBody(), PRODUCTS.CATEGORY)).toBe(
        "Gadget",
      );

      await waitFor(() =>
        expect(getFunnelHeaders()).toEqual(["Doohickey", "Gizmo", "Widget"]),
      );
    },
  );

  it("should work on native queries with null dimension values (metabase#45255)", async () => {
    const query =
      "select 'foo' step, 10 v union all select 'baz', 8 union all select null, 6 union all select 'bar', 4";
    await setupFunnelQuestion({
      card: createMockUnsavedCard({
        display: "funnel",
        displayIsLocked: true,
        visualization_settings: {},
        dataset_query: Lib.toJsQuery(
          Lib.createTestNativeQuery(SAMPLE_PROVIDER, { query }),
        ),
      }),
      respond: (body) =>
        getIn(body, ["database"]) === SAMPLE_DB_ID &&
        getIn(body, ["stages", 0, "native"]) === query
          ? createDataset(
              [
                createNativeColumn("STEP", "type/Text"),
                createNativeColumn("V", "type/Integer"),
              ],
              [
                ["foo", 10],
                ["baz", 8],
                [null, 6],
                ["bar", 4],
              ],
            )
          : EMPTY_DATASET,
    });
    await userEvent.click(screen.getByTestId("viz-settings-button"));
    const sidebar = await screen.findByTestId("chartsettings-sidebar");

    // has (empty) in the settings sidebar
    expect(within(sidebar).getByText("(empty)")).toBeInTheDocument();

    // can reorder (empty)
    expect(getRowNames()).toEqual(["foo", "baz", "(empty)", "bar"]);
    mockItemRects();
    await dragRow({ from: 0, to: 2 });
    expect(getRowNames()).toEqual(["baz", "(empty)", "foo", "bar"]);

    // has (empty) in the chart, in the new order
    expect(getFunnelHeaders()).toEqual(["baz", "(empty)", "foo", "bar"]);
    expect(
      within(screen.getByTestId("funnel-chart")).getByText("(empty)"),
    ).toBeInTheDocument();
  });
});
