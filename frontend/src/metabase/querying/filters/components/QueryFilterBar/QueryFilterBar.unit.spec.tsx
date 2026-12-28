import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { type Ref, createRef, useImperativeHandle, useState } from "react";

import {
  editPill,
  focusBar,
  getEditor,
  getPillTexts,
  getTiptapEditor,
  typeText,
} from "__support__/filter-bar";
import {
  setupAdhocStatsQueryEndpoint,
  setupDatabaseEndpoints,
  setupFieldSearchValuesEndpoint,
  setupFieldSearchValuesErrorEndpoint,
  setupFieldValuesEndpoint,
  setupFieldValuesErrorEndpoint,
  setupRemappedFieldValueEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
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
import { selectMetadataProvider } from "metabase/metadata-store";
import type { State } from "metabase/redux/store";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_PROVIDER,
  columnFinder,
} from "metabase-lib/test-helpers";
import type {
  Database,
  Dataset,
  Field,
  FieldValuesType,
} from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockFieldDimension,
  createMockFieldValues,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE,
  PEOPLE_ID,
  PRODUCTS,
  PRODUCTS_ID,
  PRODUCT_CATEGORY_VALUES,
  SAMPLE_DB_ID,
  createOrdersProductIdField,
  createOrdersQuantityField,
  createOrdersTable,
  createPeopleIdField,
  createPeopleTable,
  createProductsCategoryField,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  createQuery,
  createQueryWithCoordinateFilter,
  createQueryWithExcludeDateFilter,
  createQueryWithNumberFilter,
  createQueryWithSpecificDateFilter,
  createQueryWithStringFilter,
  createQueryWithTimeFilter,
  createSummarizedQuery,
  findStringColumn,
  storeInitialState,
} from "../FilterPicker/test-utils";

import { QueryFilterBar } from "./QueryFilterBar";
import { createAutoRunQuery } from "./stats/test-utils";

type SetupOpts = {
  query?: Lib.Query;
  database?: Database;
  state?: State;
};

type HostHandle = {
  setQuery: (query: Lib.Query) => void;
};

const setup = async ({
  query = createQuery(),
  database = createSampleDatabase(),
  state = storeInitialState,
}: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Lib.Query]>();

  setupDatabaseEndpoints(database);

  const hostRef = createRef<HostHandle>();

  const Wrapper = ({ ref }: { ref: Ref<HostHandle> }) => {
    const [currentQuery, setCurrentQuery] = useState(query);
    useImperativeHandle(ref, () => ({ setQuery: setCurrentQuery }));
    const handleChange = (newQuery: Lib.Query) => {
      setCurrentQuery(newQuery);
      onChange(newQuery);
    };
    const filterQuery = Lib.ensureFilterStage(currentQuery);
    return (
      <QueryFilterBar
        query={filterQuery}
        location="question_header"
        onChange={handleChange}
      />
    );
  };

  renderWithProviders(<Wrapper ref={hostRef} />, { storeInitialState: state });
  await act(() => Promise.resolve());

  const getNewQuery = () => checkNotNull(onChange.mock.lastCall)[0];

  const sendQuery = (nextQuery: Lib.Query) =>
    act(async () => hostRef.current?.setQuery(nextQuery));

  return { getNewQuery, onChange, sendQuery };
};

const createQueryWithOpaqueFilters = (values: string[]) => {
  const query = createQuery();
  const column = findStringColumn(query);
  return values.reduce(
    (query, value) =>
      Lib.filter(
        query,
        0,
        Lib.stringFilterClause({
          operator: "contains",
          column,
          values: [value],
          options: { caseSensitive: true },
        }),
      ),
    query,
  );
};

const getFilterNames = (query: Lib.Query, stageIndex: number) =>
  Lib.filters(query, stageIndex).map(
    (filter) => Lib.displayInfo(query, stageIndex, filter).displayName,
  );

type ColumnSource = "table" | "model" | "native model";

type ModelColumn = {
  tableId: number;
  fieldName: string;
  fieldDisplayName: string;
  createField: (opts: Partial<Field>) => Field;
};

type Remapping = ModelColumn & {
  name: string;
  fieldId: number;
  displayFieldId: number;
  value: number;
  label: string;
  searchText: string;
};

const REMAPPINGS: Remapping[] = [
  {
    name: "type/PK -> type/Name remapping",
    tableId: PEOPLE_ID,
    fieldId: PEOPLE.ID,
    displayFieldId: PEOPLE.NAME,
    fieldName: "ID",
    fieldDisplayName: "ID",
    createField: createPeopleIdField,
    value: 1,
    label: "Hudson Borer",
    searchText: "hud",
  },
  {
    name: "type/FK -> column remapping",
    tableId: ORDERS_ID,
    fieldId: ORDERS.PRODUCT_ID,
    displayFieldId: PRODUCTS.TITLE,
    fieldName: "PRODUCT_ID",
    fieldDisplayName: "Product ID",
    createField: (opts) =>
      createOrdersProductIdField({
        dimensions: [
          createMockFieldDimension({
            field_id: ORDERS.PRODUCT_ID,
            type: "external",
            human_readable_field_id: PRODUCTS.TITLE,
          }),
        ],
        ...opts,
      }),
    value: 1,
    label: "Rustic Paper Wallet",
    searchText: "rus",
  },
];

const CATEGORY_COLUMN: ModelColumn = {
  tableId: PRODUCTS_ID,
  fieldName: "CATEGORY",
  fieldDisplayName: "Category",
  createField: createProductsCategoryField,
};

const REMAPPED_CASES: {
  source: ColumnSource;
  hasFieldValues: FieldValuesType;
}[] = [
  { source: "table", hasFieldValues: "list" },
  { source: "table", hasFieldValues: "search" },
  { source: "model", hasFieldValues: "list" },
  { source: "model", hasFieldValues: "search" },
  { source: "native model", hasFieldValues: "list" },
  { source: "native model", hasFieldValues: "search" },
];

const MODEL_ID = 10;

const getColumnName = (column: ModelColumn, source: ColumnSource) =>
  source === "native model" ? column.fieldName : column.fieldDisplayName;

const createModelSetup = ({
  column,
  source,
  hasFieldValues,
}: {
  column: ModelColumn;
  source: ColumnSource;
  hasFieldValues: FieldValuesType;
}) => {
  const field = column.createField({ has_field_values: hasFieldValues });
  const tables = [
    createOrdersTable(),
    createPeopleTable(),
    createProductsTable(),
  ].map((table) => ({
    ...table,
    fields: table.fields?.map((tableField) =>
      tableField.id === field.id ? field : tableField,
    ),
  }));
  const database = createSampleDatabase({ tables });
  const databaseState = createMockState({
    entities: createMockEntitiesState({ databases: [database] }),
  });
  const databaseProvider = selectMetadataProvider(databaseState, database.id);
  const isNative = source === "native model";
  const columnName = getColumnName(column, source);
  const model = createMockCard({
    id: MODEL_ID,
    type: "model",
    dataset_query: isNative
      ? Lib.createTestJsNativeQuery(databaseProvider, {
          query: "select * from source",
        })
      : Lib.createTestJsQuery(databaseProvider, {
          stages: [{ source: { type: "table", id: column.tableId } }],
        }),
    result_metadata: [
      createMockColumn({
        id: field.id,
        table_id: column.tableId,
        name: column.fieldName,
        display_name: columnName,
        base_type: field.base_type,
        effective_type: field.effective_type,
        semantic_type: field.semantic_type,
        source: isNative ? "native" : "fields",
        field_ref: isNative
          ? ["field", column.fieldName, { "base-type": field.base_type }]
          : ["field", field.id, null],
      }),
    ],
  });
  const state = createMockState({
    entities: createMockEntitiesState({
      databases: [database],
      questions: [model],
    }),
  });
  const provider = selectMetadataProvider(state, database.id);
  const query =
    source === "table"
      ? Lib.createTestQuery(provider, {
          stages: [{ source: { type: "table", id: column.tableId } }],
        })
      : Lib.createTestQuery(provider, {
          stages: [{ source: { type: "card", id: MODEL_ID } }],
        });
  return { state, query };
};

describe("QueryFilterBar", () => {
  it("shows a number operator as a math symbol", async () => {
    const { query } = createQueryWithNumberFilter({
      operator: "!=",
      values: [5],
    });
    await setup({ query });

    expect(getPillTexts()).toEqual(["Total≠5"]);
  });

  it("adds a filter typed by column, operator and value", async () => {
    const { getNewQuery } = await setup();
    await focusBar();

    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNewQuery(), 0)).toEqual(["Tax is greater than 5"]);
  });

  it("shows multi-value filters from the filter picker as editable pills", async () => {
    const { query: numberQuery } = createQueryWithNumberFilter({
      operator: "=",
      values: [1, 2],
    });
    const { query } = createQueryWithStringFilter({
      query: numberQuery,
      operator: "!=",
      values: ["a", "b"],
    });
    await setup({ query });

    expect(getPillTexts()).toEqual([
      "Total=1, 2",
      "Product → Descriptionis nota, b",
    ]);
  });

  it("orders the values of a range typed from high to low", async () => {
    const { getNewQuery } = await setup();
    await focusBar();

    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("between");
    await userEvent.keyboard("{Enter}");
    await typeText("10");
    await userEvent.keyboard("{Tab}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNewQuery(), 0)).toEqual([
      "Tax is between 5 and 10",
    ]);
    expect(getPillTexts()).toEqual(["Taxbetween5and10"]);
  });

  it("adds a boolean filter by its operator alone", async () => {
    const { getNewQuery } = await setup();
    await focusBar();

    await typeText("active");
    await userEvent.keyboard("{Enter}");
    await typeText("is false");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNewQuery(), 0)).toEqual(["Is Active is false"]);
    expect(getPillTexts()).toEqual(["User → Is Activeis false"]);
  });

  it("names a column of a joined table with its table in the draft and in the pill", async () => {
    setupFieldValuesEndpoint(PRODUCT_CATEGORY_VALUES);
    await setup();
    await focusBar();

    await typeText("categ");
    expect(await screen.findByText("Category")).toBeInTheDocument();
    await userEvent.keyboard("{Enter}");
    expect(screen.getByText("Product → Category")).toBeInTheDocument();

    await userEvent.click(screen.getByText("is", { exact: true }));
    await userEvent.click(await screen.findByRole("option", { name: "Gizmo" }));
    await userEvent.keyboard("{Enter}");

    expect(getPillTexts()).toEqual(["Product → CategoryisGizmo"]);
  });

  it("does not add a number filter with a text value", async () => {
    const { onChange } = await setup();
    await focusBar();

    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("abc");
    await userEvent.keyboard("{Enter}");

    expect(onChange).not.toHaveBeenCalled();
  });

  it("puts a filter on a summary into the next stage", async () => {
    const { getNewQuery } = await setup({ query: createSummarizedQuery() });
    await focusBar();

    await typeText("count");
    await userEvent.click(screen.getByRole("option", { name: /Count$/ }));
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNewQuery(), 1)).toEqual([
      "Count is greater than 5",
    ]);
  });

  it("adds a filter on a column of the next stage from its filter picker", async () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
          breakouts: [
            { type: "column", name: "LATITUDE", sourceFieldId: ORDERS.USER_ID },
          ],
        },
      ],
    });
    const { getNewQuery } = await setup({ query });
    await focusBar();

    await typeText("latitude");
    const [, nextStageOption] = screen.getAllByRole("option", {
      name: /Latitude$/,
    });
    await userEvent.click(nextStageOption);
    const picker = screen.getByTestId("coordinate-filter-picker");
    await userEvent.type(within(picker).getByPlaceholderText("Min"), "10");
    await userEvent.click(
      within(picker).getByRole("button", { name: "Add filter" }),
    );

    expect(getFilterNames(getNewQuery(), 0)).toEqual([]);
    expect(getFilterNames(getNewQuery(), 1)).toHaveLength(1);
  });

  it("opens the filter picker with the edited filter", async () => {
    await setup({ query: createQueryWithOpaqueFilters(["Gi", "Ba"]) });

    await editPill(0);

    expect(screen.getByText("Gi")).toBeInTheDocument();
    expect(screen.queryByText("Ba")).not.toBeInTheDocument();
  });

  describe.each([
    {
      columnType: "time",
      text: "time",
      option: /Time$/,
      pickerTestId: "time-filter-picker",
      createFilteredQuery: () => createQueryWithTimeFilter().query,
    },
    {
      columnType: "coordinate",
      text: "latitude",
      option: /Latitude$/,
      pickerTestId: "coordinate-filter-picker",
      input: { placeholder: "Min", value: "10" },
      createFilteredQuery: () => createQueryWithCoordinateFilter().query,
    },
  ])(
    "$columnType column without operators",
    ({ text, option, pickerTestId, input, createFilteredQuery }) => {
      it("adds a filter from the filter picker", async () => {
        const { getNewQuery } = await setup();
        await focusBar();

        await typeText(text);
        await userEvent.click(screen.getByRole("option", { name: option }));
        const picker = screen.getByTestId(pickerTestId);
        if (input) {
          await userEvent.type(
            within(picker).getByPlaceholderText(input.placeholder),
            input.value,
          );
        }
        await userEvent.click(
          within(picker).getByRole("button", { name: "Add filter" }),
        );

        expect(getFilterNames(getNewQuery(), 0)).toHaveLength(1);
        expect(screen.queryByTestId(pickerTestId)).not.toBeInTheDocument();
      });

      it("edits a filter in the filter picker", async () => {
        await setup({ query: createFilteredQuery() });

        await editPill(0);

        expect(await screen.findByTestId(pickerTestId)).toBeInTheDocument();
      });
    },
  );

  it("adds a filter from the custom expression editor", async () => {
    const { getNewQuery } = await setup();
    await focusBar();

    await userEvent.click(screen.getByText("Custom expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(input).toHaveProperty("readOnly", false));
    await userEvent.type(input, "[[Total] > [[Discount]");
    await userEvent.tab();
    const button = screen.getByRole("button", { name: "Done" });
    await waitFor(() => expect(button).toBeEnabled());
    await userEvent.click(button);

    const [filter] = Lib.filters(getNewQuery(), 0);
    expect(Lib.displayInfo(getNewQuery(), 0, filter).displayName).toBe(
      "Total is greater than Discount",
    );
  });

  it("shows the filters of a query changed outside the bar", async () => {
    const { onChange, sendQuery } = await setup();

    const { query } = createQueryWithNumberFilter({
      operator: ">",
      values: [5],
    });
    await sendQuery(query);

    expect(getPillTexts()).toEqual(["Total>5"]);
    expect(onChange).not.toHaveBeenCalled();
  });

  it("shows the filters of a query that lost a stage outside the bar", async () => {
    const filterQuery = Lib.ensureFilterStage(createSummarizedQuery());
    const column = columnFinder(
      filterQuery,
      Lib.filterableColumns(filterQuery, 1),
    )(null, "count");
    const query = Lib.filter(
      filterQuery,
      1,
      Lib.numberFilterClause({ operator: ">", column, values: [5] }),
    );
    const { sendQuery } = await setup({ query });

    await sendQuery(createQuery());

    expect(getPillTexts()).toEqual([]);
  });

  describe("first stage with only a filter", () => {
    const createLaterLimitQuery = (limit: number) => {
      const { query } = createQueryWithNumberFilter({
        operator: ">",
        values: [5],
      });
      return Lib.limit(Lib.appendStage(query), 1, limit);
    };

    it("keeps the filter when the limit of a later stage changes", async () => {
      const { onChange, sendQuery } = await setup({
        query: createLaterLimitQuery(10),
      });

      await sendQuery(createLaterLimitQuery(20));

      expect(getPillTexts()).toEqual(["Total>5"]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("removes the filter and keeps the later stage", async () => {
      const { getNewQuery } = await setup({ query: createLaterLimitQuery(10) });

      await userEvent.click(
        screen.getByRole("button", { name: "Remove filter" }),
      );

      expect(getPillTexts()).toEqual([]);
      expect(getFilterNames(getNewQuery(), 0)).toEqual([]);
      expect(Lib.currentLimit(getNewQuery(), 0)).toBeNull();
      expect(Lib.currentLimit(getNewQuery(), 1)).toBe(10);
    });
  });

  it("keeps the typed parentheses after its own change", async () => {
    const { query } = createQueryWithNumberFilter({
      operator: ">",
      values: [5],
    });
    const { onChange } = await setup({ query });
    act(() => {
      const editor = getTiptapEditor();
      editor?.view.focus();
      editor?.commands.setTextSelection(editor.state.doc.content.size);
    });

    await typeText("and");
    await userEvent.keyboard("{Enter}");
    await typeText("(");
    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(within(getEditor()).getByText("(")).toBeInTheDocument();
  });

  describe("analytics", () => {
    const setupTracking = () =>
      jest.spyOn(Analytics, "trackSimpleEvent").mockClear();

    const addTaxFilter = async () => {
      await typeText("tax");
      await userEvent.keyboard("{Enter}");
      await typeText("greater than");
      await userEvent.keyboard("{Enter}");
      await typeText("5");
      await userEvent.keyboard("{Enter}");
    };

    it("tracks an added filter once it is applied", async () => {
      const trackSimpleEvent = setupTracking();
      await setup();
      await focusBar();
      await typeText("tax");
      await userEvent.keyboard("{Enter}");
      expect(trackSimpleEvent).not.toHaveBeenCalled();

      await typeText("greater than");
      await userEvent.keyboard("{Enter}");
      await typeText("5");
      await userEvent.keyboard("{Enter}");

      expect(trackSimpleEvent.mock.calls).toEqual([
        [
          {
            event: "filter_bar_filter_added",
            triggered_from: "question_header",
            event_detail: "column",
          },
        ],
      ]);
    });

    it("tracks an edited filter", async () => {
      const trackSimpleEvent = setupTracking();
      const { query } = createQueryWithNumberFilter({
        operator: ">",
        values: [5],
      });
      const { getNewQuery } = await setup({ query });

      await editPill(0);
      await typeText("7");
      await userEvent.keyboard("{Enter}");

      expect(Lib.filters(getNewQuery(), 0)).toHaveLength(1);
      expect(trackSimpleEvent.mock.calls).toEqual([
        [
          {
            event: "filter_bar_filter_edited",
            triggered_from: "question_header",
            event_detail: "column",
          },
        ],
      ]);
    });

    it("tracks every filter removed by clearing the bar", async () => {
      const trackSimpleEvent = setupTracking();
      await setup({ query: createQueryWithOpaqueFilters(["Gi", "Ba"]) });

      await userEvent.click(screen.getByLabelText("Clear all filters"));

      const removedEvent = {
        event: "filter_bar_filter_removed",
        triggered_from: "question_header",
        event_detail: "column",
      };
      expect(trackSimpleEvent.mock.calls).toEqual([
        [removedEvent],
        [removedEvent],
      ]);
    });

    it("tracks a filter created in the custom expression editor", async () => {
      const trackSimpleEvent = setupTracking();
      await setup();
      await focusBar();

      await userEvent.click(screen.getByText("Custom expression"));
      const input = await screen.findByTestId("custom-expression-query-editor");
      await waitFor(() => expect(input).toHaveProperty("readOnly", false));
      await userEvent.type(input, "[[Total] > 5");
      await userEvent.tab();
      const button = screen.getByRole("button", { name: "Done" });
      await waitFor(() => expect(button).toBeEnabled());
      await userEvent.click(button);

      expect(trackSimpleEvent.mock.calls).toEqual([
        [
          {
            event: "filter_bar_filter_added",
            triggered_from: "question_header",
            event_detail: "column",
          },
        ],
        [
          {
            event: "filter_bar_custom_expression_created",
            triggered_from: "question_header",
          },
        ],
      ]);
    });

    it("tracks an edited custom expression by its kind before the edit", async () => {
      const trackSimpleEvent = setupTracking();
      const query = createQuery();
      const findColumn = columnFinder(query, Lib.filterableColumns(query, 0));
      const { getNewQuery } = await setup({
        query: Lib.filter(
          query,
          0,
          Lib.expressionClause(">", [
            findColumn("ORDERS", "TOTAL"),
            findColumn("ORDERS", "DISCOUNT"),
          ]),
        ),
      });

      await editPill(0);
      const input = await screen.findByTestId("custom-expression-query-editor");
      await waitFor(() => expect(input).toHaveProperty("readOnly", false));
      await userEvent.clear(input);
      await userEvent.type(input, "[[Total] > 5");
      await userEvent.tab();
      const button = screen.getByRole("button", { name: "Done" });
      await waitFor(() => expect(button).toBeEnabled());
      await userEvent.click(button);

      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Total is greater than 5",
      ]);
      expect(trackSimpleEvent.mock.calls).toEqual([
        [
          {
            event: "filter_bar_filter_edited",
            triggered_from: "question_header",
            event_detail: "custom_expression",
          },
        ],
      ]);
    });

    it("tracks the first OR", async () => {
      const trackSimpleEvent = setupTracking();
      await setup({ query: createQueryWithOpaqueFilters(["Gi"]) });
      await focusBar();
      // the click leaves the caret before the pill in jsdom
      act(() => {
        const editor = checkNotNull(getTiptapEditor());
        editor.commands.setTextSelection(editor.state.doc.content.size);
      });

      await typeText("or");
      await userEvent.keyboard("{Enter}");
      await addTaxFilter();

      expect(trackSimpleEvent.mock.calls.map(([{ event }]) => event)).toEqual([
        "filter_bar_filter_added",
        "filter_bar_or_added",
      ]);
    });

    it("does not track filters changed outside the bar", async () => {
      const trackSimpleEvent = setupTracking();
      const { sendQuery } = await setup();

      await sendQuery(createQueryWithOpaqueFilters(["Gi", "Ba"]));
      expect(getPillTexts()).toHaveLength(2);
      expect(trackSimpleEvent).not.toHaveBeenCalled();

      await focusBar();
      await addTaxFilter();

      expect(trackSimpleEvent.mock.calls.map(([{ event }]) => event)).toEqual([
        "filter_bar_filter_added",
      ]);
    });
  });

  describe("dates", () => {
    const pickCreatedAt = async () => {
      await focusBar();
      await typeText("created at");
      const [ordersCreatedAt] = screen.getAllByRole("option", {
        name: /Created At$/,
      });
      await userEvent.click(ordersCreatedAt);
    };

    const pickDateOperator = async (name: string) => {
      await pickCreatedAt();
      await userEvent.click(screen.getByRole("option", { name }));
    };

    const setupBeforePill = () => {
      const { query } = createQueryWithSpecificDateFilter({
        operator: "<",
        values: [new Date(2020, 1, 15)],
      });
      return setup({ query });
    };

    const pickEditedPillOperator = async (name: string) => {
      await editPill(0);
      await screen.findByRole("tab", { name: "Before" });
      await userEvent.click(within(getEditor()).getByText("before"));
      await userEvent.click(await screen.findByRole("option", { name }));
    };

    it("lists the options of the standard date picker as operators", async () => {
      await setup();
      await pickCreatedAt();

      const options = screen
        .getAllByRole("option")
        .map((option) => option.textContent);
      expect(options).toEqual([
        "Today",
        "Yesterday",
        "Previous week",
        "Previous 7 days",
        "Previous 30 days",
        "Previous month",
        "Previous 3 months",
        "Previous 12 months",
        "Fixed date range…",
        "Relative date range…",
        "Exclude…",
      ]);
    });

    it("adds a filter picked in the fixed date range picker", async () => {
      const { getNewQuery } = await setup();
      await pickDateOperator("Fixed date range…");

      await userEvent.click(await screen.findByRole("tab", { name: "Before" }));
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));

      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        expect.stringMatching(/^Created At is before /),
      ]);
      expect(getPillTexts()).toEqual([
        expect.stringMatching(/^Created Atbefore[A-Z]/),
      ]);
    });

    it("goes back from the date picker to the date operators", async () => {
      await setup();
      await pickDateOperator("Fixed date range…");

      await userEvent.click(
        await screen.findByRole("button", { name: "Back" }),
      );

      expect(
        await screen.findByRole("option", { name: "Fixed date range…" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("tab", { name: "Before" }),
      ).not.toBeInTheDocument();
    });

    it("shows a picked relative range that equals a shortcut as the shortcut", async () => {
      await setup();
      await pickDateOperator("Relative date range…");

      await userEvent.click(
        await screen.findByRole("button", { name: "Apply" }),
      );

      expect(getPillTexts()).toEqual(["Created Atin previous 30 days"]);
    });

    it("opens the picker of a date pill with its value", async () => {
      await setupBeforePill();
      expect(getPillTexts()).toEqual(["Created AtbeforeFebruary 15, 2020"]);

      await editPill(0);

      expect(
        await screen.findByRole("tab", { name: "Before" }),
      ).toHaveAttribute("aria-selected", "true");
    });

    it("drops the date of an edited pill when another date picker is picked", async () => {
      await setupBeforePill();

      await pickEditedPillOperator("Relative date range…");

      expect(
        await screen.findByRole("tab", { name: "Previous" }),
      ).toBeInTheDocument();
      expect(getEditor()).not.toHaveTextContent("February 15, 2020");
    });

    it("keeps the date of an edited pill when its date picker is picked again", async () => {
      await setupBeforePill();

      await pickEditedPillOperator("Fixed date range…");

      expect(
        await screen.findByRole("tab", { name: "Before" }),
      ).toHaveAttribute("aria-selected", "true");
      expect(getEditor()).toHaveTextContent("February 15, 2020");
    });

    it.each([
      [
        "Relative date range…",
        () => screen.getByRole("tab", { name: "Previous" }),
      ],
      [
        "Exclude…",
        () => screen.getByRole("button", { name: "Days of the week…" }),
      ],
    ])(
      "focuses the first option of the %s picker rather than Back",
      async (name, getFirstOption) => {
        await setup();
        await pickDateOperator(name);

        await waitFor(() => expect(getFirstOption()).toHaveFocus());
      },
    );

    it("focuses Select all in the picker of an exclude pill rather than Back", async () => {
      const { query } = createQueryWithExcludeDateFilter({
        values: [1, 2],
        unit: "day-of-week",
      });
      await setup({ query });

      await editPill(0);

      await waitFor(() =>
        expect(
          screen.getByRole("checkbox", { name: "Select all" }),
        ).toHaveFocus(),
      );
    });

    it("adds a shortcut filter at once and shows it as the operator", async () => {
      const { getNewQuery } = await setup();
      await pickDateOperator("Today");

      expect(getFilterNames(getNewQuery(), 0)).toEqual(["Created At is today"]);
      expect(getPillTexts()).toEqual(["Created Atis today"]);
    });
  });

  describe("value list", () => {
    const goToValues = async (column: string, operator: string) => {
      await focusBar();
      await typeText(column);
      await userEvent.keyboard("{Enter}");
      await userEvent.click(
        within(screen.getByRole("listbox")).getByText(operator, {
          exact: true,
        }),
      );
    };

    const getValueOption = (name: string) =>
      screen.findByRole("option", { name });

    const getFilterValues = (query: Lib.Query) =>
      Lib.filters(query, 0).map((filter) => {
        const parts = Lib.filterParts(query, 0, filter);
        return parts && "values" in parts ? parts.values : null;
      });

    beforeEach(() => {
      setupFieldValuesEndpoint(PRODUCT_CATEGORY_VALUES);
    });

    describe("stats", () => {
      const STATS_PATH = "path:/api/dataset/stats";

      const setupStats = () =>
        setupAdhocStatsQueryEndpoint(
          createMockDataset({
            data: {
              rows: [
                ["Gadget", 53],
                ["Widget", 54],
              ],
            },
          }),
        );

      it("shows the row count of each value", async () => {
        setupStats();
        await setup({ query: createAutoRunQuery() });
        await goToValues("category", "is");

        expect(await screen.findByText("53")).toBeInTheDocument();
        expect(screen.getByText("54")).toBeInTheDocument();
        expect(screen.getAllByText("0")).toHaveLength(2);
      });

      const createStringClause = (
        query: Lib.Query,
        columnName: string,
        value: string,
      ) =>
        Lib.stringFilterClause({
          operator: "=",
          column: findStringColumn(query, "PRODUCTS", columnName),
          values: [value],
          options: {},
        });

      const getStatsRequest = async () => {
        await waitFor(() =>
          expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(1),
        );
        const statsCall = fetchMock.callHistory.lastCall(STATS_PATH);
        const statsQuery: unknown = await statsCall?.request?.json();
        return JSON.stringify(statsQuery);
      };

      it("leaves the edited filter out of its stats", async () => {
        setupStats();
        const emptyQuery = createAutoRunQuery();
        const vendorQuery = Lib.filter(
          emptyQuery,
          0,
          createStringClause(emptyQuery, "VENDOR", "Acme"),
        );
        const query = Lib.filter(
          vendorQuery,
          0,
          createStringClause(emptyQuery, "CATEGORY", "Gadget"),
        );
        await setup({ query });

        await editPill(1);

        const statsRequest = await getStatsRequest();
        expect(statsRequest).toContain("Acme");
        expect(statsRequest).not.toContain("Gadget");
      });

      it("leaves the whole OR of the edited filter out of its stats", async () => {
        setupStats();
        const emptyQuery = createAutoRunQuery();
        const vendorQuery = Lib.filter(
          emptyQuery,
          0,
          createStringClause(emptyQuery, "VENDOR", "Acme"),
        );
        const query = Lib.filter(
          vendorQuery,
          0,
          Lib.expressionClause("or", [
            createStringClause(emptyQuery, "CATEGORY", "Gadget"),
            createStringClause(emptyQuery, "CATEGORY", "Widget"),
          ]),
        );
        await setup({ query });

        await editPill(1);

        const statsRequest = await getStatsRequest();
        expect(statsRequest).toContain("Acme");
        expect(statsRequest).not.toContain("Gadget");
        expect(statsRequest).not.toContain("Widget");
      });

      it("keeps the filters in the stats of a new filter", async () => {
        setupStats();
        const emptyQuery = createAutoRunQuery();
        const query = Lib.filter(
          emptyQuery,
          0,
          createStringClause(emptyQuery, "VENDOR", "Acme"),
        );
        await setup({ query });

        await goToValues("category", "is");

        expect(await getStatsRequest()).toContain("Acme");
      });

      it("keeps the stage of the only filter that is edited", async () => {
        setupStats();
        const emptyQuery = createAutoRunQuery();
        const summarizedQuery = Lib.aggregateByCount(
          Lib.breakout(
            emptyQuery,
            0,
            columnFinder(emptyQuery, Lib.breakoutableColumns(emptyQuery, 0))(
              "PRODUCTS",
              "CATEGORY",
            ),
          ),
          0,
        );
        const filterQuery = Lib.ensureFilterStage(summarizedQuery);
        const query = Lib.filter(
          filterQuery,
          1,
          Lib.stringFilterClause({
            operator: "=",
            column: columnFinder(
              filterQuery,
              Lib.filterableColumns(filterQuery, 1),
            )("PRODUCTS", "CATEGORY"),
            values: ["Gadget"],
            options: {},
          }),
        );
        await setup({ query });

        await editPill(0);

        const statsRequest = await getStatsRequest();
        expect(statsRequest.match(/mbql\.stage\/mbql/g)).toHaveLength(2);
        expect(statsRequest).not.toContain("Gadget");
      });

      it("lets a value be picked before the stats arrive", async () => {
        setupAdhocStatsQueryEndpoint(() => new Promise<Dataset>(() => {}));
        const { getNewQuery } = await setup({
          query: createAutoRunQuery(),
        });
        await goToValues("category", "is");

        await userEvent.click(await getValueOption("Gadget"));
        await userEvent.keyboard("{Enter}");

        expect(getFilterValues(getNewQuery())).toEqual([["Gadget"]]);
      });

      it("does not ask for stats of a column with search", async () => {
        setupStats();
        await setup({ query: createAutoRunQuery() });
        await goToValues("email", "is");

        expect(screen.getByText(/^Search by .*Email$/)).toBeInTheDocument();
        expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
      });
    });

    it("adds the checked values on Enter", async () => {
      const { onChange, getNewQuery } = await setup();
      await goToValues("category", "is");

      expect(await getValueOption("Select all")).toBeInTheDocument();
      await userEvent.click(await getValueOption("Gadget"));
      await userEvent.click(await getValueOption("Widget"));

      expect(onChange).not.toHaveBeenCalled();
      expect(await getValueOption("Gadget")).toBeChecked();

      await userEvent.keyboard("{Enter}");

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(getFilterValues(getNewQuery())).toEqual([["Gadget", "Widget"]]);
    });

    it("checks the first match of the typed text on Enter", async () => {
      const { onChange, getNewQuery } = await setup();
      await goToValues("category", "is not");
      await getValueOption("Gadget");

      await typeText("wid");
      await userEvent.keyboard("{Enter}");

      expect(onChange).not.toHaveBeenCalled();
      expect(await getValueOption("Widget")).toBeChecked();

      await userEvent.keyboard("{Enter}");

      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Category is not Widget",
      ]);
    });

    it("adds a typed value the list does not have", async () => {
      const { getNewQuery } = await setup();
      await goToValues("category", "is");
      await getValueOption("Gadget");

      await typeText("Gear");

      expect(screen.getByText("Press Enter to add “Gear”")).toBeInTheDocument();
      await userEvent.keyboard("{Enter}");
      expect(getFilterValues(getNewQuery())).toEqual([["Gear"]]);
    });

    it("does not show a list for an operator that matches part of a value", async () => {
      await setup();

      await goToValues("category", "contains");

      expect(screen.queryByRole("option")).not.toBeInTheDocument();
    });

    it("searches the values of a column that is too large to list", async () => {
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, "bob", [
        ["bob@example.com"],
        ["bobby@example.com"],
      ]);
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, undefined, [
        ["bobby@example.com"],
      ]);
      const { onChange, getNewQuery } = await setup();
      await goToValues("email", "is");

      expect(screen.getByText(/^Search by .*Email$/)).toBeInTheDocument();

      await typeText("bob");
      await userEvent.click(await getValueOption("bobby@example.com"));
      await userEvent.keyboard("{Enter}");

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(getFilterValues(getNewQuery())).toEqual([["bobby@example.com"]]);
    });

    it("lists other values after a found value is picked", async () => {
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, "bob", [
        ["bobby@example.com"],
      ]);
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, undefined, [
        ["ann@example.com"],
        ["bobby@example.com"],
      ]);
      const { getNewQuery } = await setup();
      await goToValues("email", "is");

      await typeText("bob");
      await userEvent.click(await getValueOption("bobby@example.com"));
      await userEvent.click(await getValueOption("ann@example.com"));
      expect(await getValueOption("bobby@example.com")).toBeChecked();
      await userEvent.keyboard("{Enter}");

      expect(getFilterValues(getNewQuery())).toEqual([
        ["bobby@example.com", "ann@example.com"],
      ]);
    });

    it("lists loaded values right away after a found value is picked", async () => {
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, "bob", [
        ["bob@example.com"],
        ["bobby@example.com"],
      ]);
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, undefined, [
        ["ann@example.com"],
      ]);
      await setup();
      await goToValues("email", "is");

      await typeText("bob");
      await userEvent.click(await getValueOption("bobby@example.com"));
      expect(await getValueOption("ann@example.com")).toBeInTheDocument();

      await typeText("bob");
      await userEvent.click(await getValueOption("bob@example.com"));
      expect(
        screen.getByRole("option", { name: "ann@example.com" }),
      ).toBeInTheDocument();
    });

    it("lists values to add when a filter with search is edited", async () => {
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, undefined, [
        ["ann@example.com"],
        ["bob@example.com"],
      ]);
      const query = createQuery();
      const { getNewQuery } = await setup({
        query: Lib.filter(
          query,
          0,
          Lib.stringFilterClause({
            operator: "=",
            column: columnFinder(query, Lib.filterableColumns(query, 0))(
              "PEOPLE",
              "EMAIL",
            ),
            values: ["zed@example.com"],
            options: {},
          }),
        ),
      });

      await editPill(0);

      await userEvent.click(await getValueOption("ann@example.com"));
      expect(await getValueOption("zed@example.com")).toBeChecked();
      await userEvent.keyboard("{Enter}");

      expect(getFilterValues(getNewQuery())).toEqual([
        ["zed@example.com", "ann@example.com"],
      ]);
    });

    it("adds a quoted value with a comma as one value", async () => {
      const { getNewQuery } = await setup();
      await goToValues("category", "is");
      await getValueOption("Gadget");

      await typeText('"Bob, Hope"');
      await userEvent.keyboard("{Enter}");
      expect(getFilterValues(getNewQuery())).toEqual([["Bob, Hope"]]);
    });

    it("adds a typed value the search does not find", async () => {
      setupFieldSearchValuesEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL, "zed");
      const { getNewQuery } = await setup();
      await goToValues("email", "is");

      await typeText("zed");

      expect(
        await screen.findByText("Press Enter to add “zed”"),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Enter}");
      expect(getFilterValues(getNewQuery())).toEqual([["zed"]]);
    });

    it("searches the values of a list that has more values than it loaded", async () => {
      setupFieldValuesEndpoint(
        createMockFieldValues({
          field_id: PRODUCTS.VENDOR,
          values: [["Acme"], ["Balistreri"]],
          has_more_values: true,
        }),
      );
      setupFieldSearchValuesEndpoint(PRODUCTS.VENDOR, PRODUCTS.VENDOR, "nol", [
        ["Nolan Inc"],
      ]);
      const { getNewQuery } = await setup();
      await goToValues("vendor", "is");

      expect(await getValueOption("Acme")).toBeInTheDocument();
      expect(
        screen.queryByRole("option", { name: "Select all" }),
      ).not.toBeInTheDocument();

      await typeText("nol");
      await userEvent.click(await getValueOption("Nolan Inc"));
      await userEvent.keyboard("{Enter}");

      expect(getFilterValues(getNewQuery())).toEqual([["Nolan Inc"]]);
    });

    it("shows only a loader while it searches", async () => {
      setupFieldValuesEndpoint(
        createMockFieldValues({
          field_id: PRODUCTS.VENDOR,
          values: [["Acme"], ["Balistreri"]],
          has_more_values: true,
        }),
      );
      setupFieldSearchValuesEndpoint(PRODUCTS.VENDOR, PRODUCTS.VENDOR, "nol", [
        ["Nolan Inc"],
      ]);
      await setup();
      await goToValues("vendor", "is");
      await getValueOption("Acme");

      await typeText("nol");

      expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
      expect(screen.queryByRole("option")).not.toBeInTheDocument();
      expect(screen.queryByText(/Press Enter to add/)).not.toBeInTheDocument();

      expect(await getValueOption("Nolan Inc")).toBeInTheDocument();
      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
    });

    it("offers the typed text for a column without values to list or search", async () => {
      const { getNewQuery } = await setup();
      await goToValues("password", "is");

      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

      await typeText("secret");

      expect(
        await screen.findByText("Press Enter to add “secret”"),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Enter}");
      expect(getFilterValues(getNewQuery())).toEqual([["secret"]]);
    });

    it("offers the typed text when the values fail to load", async () => {
      setupFieldValuesErrorEndpoint(PRODUCTS.VENDOR);
      const { getNewQuery } = await setup();
      await goToValues("vendor", "is");

      expect(await screen.findByText("An error occurred.")).toBeInTheDocument();

      await typeText("Acme");

      expect(
        await screen.findByText("Press Enter to add “Acme”"),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Enter}");
      expect(getFilterValues(getNewQuery())).toEqual([["Acme"]]);
    });

    it("offers the typed text when the search fails", async () => {
      setupFieldSearchValuesErrorEndpoint(PEOPLE.EMAIL, PEOPLE.EMAIL);
      const { getNewQuery } = await setup();
      await goToValues("email", "is");

      await typeText("bob");

      expect(
        await screen.findByText("Press Enter to add “bob”"),
      ).toBeInTheDocument();
      await userEvent.keyboard("{Enter}");
      expect(getFilterValues(getNewQuery())).toEqual([["bob"]]);
    });

    it("keeps the picker open when its message is clicked", async () => {
      await setup();
      await goToValues("email", "is");

      await userEvent.click(screen.getByText(/^Search by .*Email$/));

      expect(screen.getByText(/^Search by .*Email$/)).toBeInTheDocument();
    });

    describe("remapped values", () => {
      const createRemappedProductId = (hasFieldValues: FieldValuesType) => {
        const ordersFields = createOrdersTable().fields ?? [];
        const database = createSampleDatabase({
          tables: [
            createOrdersTable({
              fields: ordersFields.map((field) =>
                field.id === ORDERS.PRODUCT_ID
                  ? createOrdersProductIdField({
                      has_field_values: hasFieldValues,
                      dimensions: [
                        createMockFieldDimension({
                          field_id: ORDERS.PRODUCT_ID,
                          type: "external",
                          human_readable_field_id: PRODUCTS.TITLE,
                        }),
                      ],
                    })
                  : field,
              ),
            }),
            createPeopleTable(),
            createProductsTable(),
          ],
        });
        const state = createMockState({
          entities: createMockEntitiesState({ databases: [database] }),
        });
        const provider = selectMetadataProvider(state, database.id);
        const query = Lib.createTestQuery(provider, DEFAULT_TEST_QUERY);
        return { database, state, query };
      };

      const createProductIdFilter = (query: Lib.Query, value: number) =>
        Lib.filter(
          query,
          0,
          Lib.numberFilterClause({
            operator: "=",
            column: columnFinder(query, Lib.filterableColumns(query, 0))(
              "ORDERS",
              "PRODUCT_ID",
            ),
            values: [value],
          }),
        );

      it("lists the display values of the column", async () => {
        setupFieldValuesEndpoint(
          createMockFieldValues({
            field_id: ORDERS.PRODUCT_ID,
            values: [
              [1, "Rustic Paper Wallet"],
              [2, "Small Marble Shoes"],
            ],
          }),
        );
        const { getNewQuery } = await setup(createRemappedProductId("list"));
        await goToValues("product id", "is");

        await userEvent.click(await getValueOption("Small Marble Shoes"));
        await userEvent.keyboard("{Enter}");

        expect(getFilterValues(getNewQuery())).toEqual([[2]]);
      });

      it("searches the values by their display values", async () => {
        setupFieldSearchValuesEndpoint(
          ORDERS.PRODUCT_ID,
          PRODUCTS.TITLE,
          "rus",
          [[1, "Rustic Paper Wallet"]],
        );
        setupFieldSearchValuesEndpoint(
          ORDERS.PRODUCT_ID,
          PRODUCTS.TITLE,
          undefined,
          [[2, "Small Marble Shoes"]],
        );
        const { getNewQuery } = await setup(createRemappedProductId("search"));
        await goToValues("product id", "is");

        expect(
          screen.getByText("Search by Title or enter an ID"),
        ).toBeInTheDocument();

        await typeText("rus");
        await userEvent.click(await getValueOption("Rustic Paper Wallet"));

        // picking a value clears the search, but keeps its label without a request
        expect(await getValueOption("Rustic Paper Wallet")).toBeChecked();

        await userEvent.keyboard("{Enter}");
        expect(getFilterValues(getNewQuery())).toEqual([[1]]);
      });

      it("shows the display values of the values of an edited filter", async () => {
        setupRemappedFieldValueEndpoint(
          ORDERS.PRODUCT_ID,
          PRODUCTS.TITLE,
          "1",
          [1, "Rustic Paper Wallet"],
        );
        setupFieldSearchValuesEndpoint(
          ORDERS.PRODUCT_ID,
          PRODUCTS.TITLE,
          undefined,
          [[2, "Small Marble Shoes"]],
        );
        const remapped = createRemappedProductId("search");
        await setup({
          ...remapped,
          query: createProductIdFilter(remapped.query, 1),
        });

        await editPill(0);

        expect(await getValueOption("Rustic Paper Wallet")).toBeChecked();
      });
    });
  });

  describe("number slider", () => {
    const STATS_PATH = "path:/api/dataset/stats";

    const setupHistogram = () =>
      setupAdhocStatsQueryEndpoint((call) =>
        createMockDataset({
          data: {
            rows: String(call.options.body).includes("stats_bin")
              ? [
                  [0, 7],
                  [40, 3],
                ]
              : [[0, 20]],
          },
        }),
      );

    const goToValues = async (column: string, operator: string) => {
      await focusBar();
      await typeText(column);
      await userEvent.keyboard("{Enter}");
      await typeText(operator);
      await userEvent.keyboard("{Enter}");
    };

    it("shows a slider over the range of the column", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("tax", "greater than");

      const slider = await screen.findByRole("slider", { hidden: true });
      expect(slider).toHaveAttribute("aria-valuemin", "0");
      expect(slider).toHaveAttribute("aria-valuemax", "20");
    });

    it("moves the slider to the typed value", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("tax", "greater than");
      await screen.findByRole("slider", { hidden: true });

      await typeText("15");

      expect(screen.getByRole("slider", { hidden: true })).toHaveAttribute(
        "aria-valuenow",
        "15",
      );
    });

    it("applies the filter when the slider is released and keeps it open", async () => {
      setupHistogram();
      const { getNewQuery, onChange } = await setup({
        query: createAutoRunQuery(),
      });
      await goToValues("tax", "greater than");
      const track = await screen.findByTestId("histogram-slider");
      jest
        .spyOn(track, "getBoundingClientRect")
        .mockReturnValue(new DOMRect(0, 0, 200, 10));

      fireEvent.mouseDown(track, { clientX: 50, clientY: 5 });
      fireEvent.mouseMove(document, { clientX: 100, clientY: 5 });
      await waitFor(() =>
        expect(screen.getByRole("slider", { hidden: true })).toHaveAttribute(
          "aria-valuenow",
          "10",
        ),
      );
      expect(onChange).not.toHaveBeenCalled();

      fireEvent.mouseUp(document);

      await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Tax is greater than 10",
      ]);
      expect(screen.getByRole("slider", { hidden: true })).toHaveAttribute(
        "aria-valuenow",
        "10",
      );

      await userEvent.keyboard("{Enter}");

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(getPillTexts()).toEqual(["Tax>10"]);
    });

    it("applies the filter on a click on the slider", async () => {
      setupHistogram();
      const { getNewQuery, onChange } = await setup({
        query: createAutoRunQuery(),
      });
      await goToValues("tax", "greater than");
      const track = await screen.findByTestId("histogram-slider");
      jest
        .spyOn(track, "getBoundingClientRect")
        .mockReturnValue(new DOMRect(0, 0, 200, 10));

      fireEvent.mouseDown(track, { clientX: 100, clientY: 5 });
      fireEvent.mouseUp(document);

      await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Tax is greater than 10",
      ]);
    });

    it.each([
      { thumb: "left", from: 0, to: 50, typed: "Tax is between 5.5 and 20" },
      {
        thumb: "right",
        from: 200,
        to: 150,
        typed: "Tax is between 0 and 15.5",
      },
    ])(
      "puts the caret into the value of the $thumb thumb",
      async ({ from, to, typed }) => {
        setupHistogram();
        const { getNewQuery, onChange } = await setup({
          query: createAutoRunQuery(),
        });
        await goToValues("tax", "between");
        const track = await screen.findByTestId("histogram-slider");
        jest
          .spyOn(track, "getBoundingClientRect")
          .mockReturnValue(new DOMRect(0, 0, 200, 10));

        fireEvent.mouseDown(track, { clientX: from, clientY: 5 });
        fireEvent.mouseMove(document, { clientX: to, clientY: 5 });
        fireEvent.mouseUp(document);
        await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));

        await typeText(".5");
        await userEvent.click(document.body);

        expect(getFilterNames(getNewQuery(), 0)).toEqual([typed]);
      },
    );

    it.each([
      { thumb: "left", from: 0, to: 50, expected: "Tax is between 5 and 500" },
      {
        thumb: "right",
        from: 200,
        to: 150,
        expected: "Tax is between -10 and 15",
      },
    ])(
      "keeps the other value outside the data when the $thumb thumb moves",
      async ({ from, to, expected }) => {
        setupHistogram();
        const { getNewQuery, onChange } = await setup({
          query: createAutoRunQuery(),
        });
        await goToValues("tax", "between");
        const track = await screen.findByTestId("histogram-slider");
        jest
          .spyOn(track, "getBoundingClientRect")
          .mockReturnValue(new DOMRect(0, 0, 200, 10));
        await typeText("-10");
        await userEvent.keyboard("{Tab}");
        await typeText("500");

        fireEvent.mouseDown(track, { clientX: from, clientY: 5 });
        fireEvent.mouseMove(document, { clientX: to, clientY: 5 });
        fireEvent.mouseUp(document);

        await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
        expect(getFilterNames(getNewQuery(), 0)).toEqual([expected]);
      },
    );

    it("shows two thumbs for a range", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("tax", "between");

      expect(
        await screen.findAllByRole("slider", { hidden: true }),
      ).toHaveLength(2);
    });

    it("shows a slider for a number column with a list of values", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("quantity", "=");

      expect(
        await screen.findByRole("slider", { hidden: true }),
      ).toBeInTheDocument();
      expect(screen.queryByRole("option")).not.toBeInTheDocument();
    });

    it("shows no slider for a foreign key", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("product id", "greater than");

      expect(
        screen.queryByRole("slider", { hidden: true }),
      ).not.toBeInTheDocument();
      expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
    });

    it("shows no slider without stats", async () => {
      setupHistogram();
      const { getNewQuery } = await setup();
      await goToValues("tax", "greater than");
      await typeText("5");
      await userEvent.keyboard("{Enter}");

      expect(
        screen.queryByRole("slider", { hidden: true }),
      ).not.toBeInTheDocument();
      expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Tax is greater than 5",
      ]);
    });
  });

  describe("filter scenarios", () => {
    const provider = selectMetadataProvider(storeInitialState, SAMPLE_DB_ID);

    const typeColumn = async (text: string, column: RegExp) => {
      await focusBar();
      await typeText(text);
      const [option] = screen.getAllByRole("option", { name: column });
      await userEvent.click(option);
    };

    const pickOption = async (name: string) =>
      userEvent.click(await screen.findByRole("option", { name }));

    const getCheckedOptions = () =>
      screen
        .getAllByRole("option")
        .filter((option) => option.getAttribute("aria-checked") === "true")
        .map((option) => option.textContent);

    const getStageFilterValues = (query: Lib.Query, stageIndex: number) =>
      Lib.filters(query, stageIndex).map((filter) => {
        const parts = Lib.filterParts(query, stageIndex, filter);
        return parts && "values" in parts ? parts.values : null;
      });

    const removePill = (index: number) =>
      userEvent.click(
        within(screen.getAllByTestId("filter-pill")[index]).getByLabelText(
          "Remove filter",
        ),
      );

    beforeEach(() => {
      setupFieldValuesEndpoint(PRODUCT_CATEGORY_VALUES);
    });

    it("filters a joined, summarized question before and after the aggregation (metabase#13534, metabase#11957, metabase#24994)", async () => {
      const joinedQuery = Lib.createTestQuery(provider, {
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
          },
        ],
      });
      const category = checkNotNull(
        Lib.breakoutableColumns(joinedQuery, 0).find(
          (column) =>
            Lib.displayInfo(joinedQuery, 0, column).longDisplayName ===
            "Products → Category",
        ),
      );
      const query = Lib.breakout(joinedQuery, 0, category);
      const { getNewQuery } = await setup({ query });

      await typeColumn("category", /Category$/);
      await userEvent.click(
        within(screen.getByRole("listbox")).getByText("is not", {
          exact: true,
        }),
      );
      await pickOption("Gizmo");
      await userEvent.keyboard("{Enter}");
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Category is not Gizmo",
      ]);
      expect(getPillTexts()).toEqual(["Products → Categoryis notGizmo"]);

      await typeColumn("count", /Count$/);
      await typeText("greater than");
      await userEvent.keyboard("{Enter}");
      await typeText("4000");
      await userEvent.keyboard("{Enter}");
      expect(getFilterNames(getNewQuery(), 1)).toEqual([
        "Count is greater than 4000",
      ]);

      await editPill(0);
      expect(
        await screen.findByRole("option", { name: "Gizmo" }),
      ).toBeChecked();
      await pickOption("Widget");
      await userEvent.keyboard("{Enter}");
      expect(getStageFilterValues(getNewQuery(), 0)).toEqual([
        ["Gizmo", "Widget"],
      ]);
      expect(getFilterNames(getNewQuery(), 1)).toEqual([
        "Count is greater than 4000",
      ]);

      await removePill(0);
      expect(getFilterNames(getNewQuery(), 0)).toEqual([]);
      expect(getFilterNames(getNewQuery(), 1)).toEqual([
        "Count is greater than 4000",
      ]);
    });

    it("adds a filter to the first stage of a question summarized twice (metabase#15620)", async () => {
      const query = Lib.createTestQuery(provider, {
        stages: [
          {
            source: { type: "table", id: PRODUCTS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
            breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
          },
          {
            aggregations: [
              {
                type: "operator",
                operator: "avg",
                args: [{ type: "column", name: "count" }],
              },
            ],
          },
        ],
      });
      const { getNewQuery } = await setup({ query });

      await typeColumn("category", /Category$/);
      await userEvent.click(
        within(screen.getByRole("listbox")).getByText("is", { exact: true }),
      );
      await pickOption("Gizmo");
      await userEvent.keyboard("{Enter}");

      expect(getFilterNames(getNewQuery(), 0)).toEqual(["Category is Gizmo"]);
      expect(getFilterNames(getNewQuery(), 1)).toEqual([]);
    });

    it("edits one of two filters on the same column (metabase#16621, metabase#24664)", async () => {
      const emptyQuery = createQuery();
      const category = findStringColumn(emptyQuery, "PRODUCTS", "CATEGORY");
      const query = ["Gadget", "Doohickey"].reduce(
        (query, value) =>
          Lib.filter(
            query,
            0,
            Lib.stringFilterClause({
              operator: "=",
              column: category,
              values: [value],
              options: {},
            }),
          ),
        emptyQuery,
      );
      const { getNewQuery } = await setup({ query });

      await editPill(0);
      await screen.findByRole("option", { name: "Gizmo" });
      expect(getCheckedOptions()).toEqual(["Gadget"]);
      await pickOption("Gizmo");
      await userEvent.keyboard("{Enter}");
      expect(getStageFilterValues(getNewQuery(), 0)).toEqual([
        ["Gadget", "Gizmo"],
        ["Doohickey"],
      ]);

      await editPill(1);
      await screen.findByRole("option", { name: "Widget" });
      expect(getCheckedOptions()).toEqual(["Doohickey"]);
      await pickOption("Widget");
      await userEvent.keyboard("{Enter}");
      expect(getStageFilterValues(getNewQuery(), 0)).toEqual([
        ["Gadget", "Gizmo"],
        ["Doohickey", "Widget"],
      ]);

      await editPill(0);
      await screen.findByRole("option", { name: "Widget" });
      expect(getCheckedOptions()).toEqual(["Gadget", "Gizmo"]);
    });

    it("edits an excluded days filter and keeps the current interval of a relative date filter (metabase#21979, metabase#12457)", async () => {
      const { getNewQuery } = await setup();

      await typeColumn("created at", /Created At$/);
      await pickOption("Exclude…");
      await userEvent.click(
        await screen.findByRole("button", { name: "Days of the week…" }),
      );
      await userEvent.click(screen.getByLabelText("Monday"));
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Created At excludes Mondays",
      ]);

      await editPill(0);
      expect(await screen.findByLabelText("Monday")).toBeChecked();
      await userEvent.click(screen.getByLabelText("Monday"));
      await userEvent.click(screen.getByLabelText("Thursday"));
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Created At excludes Thursdays",
      ]);

      await typeColumn("created at", /Created At$/);
      await pickOption("Relative date range…");
      await userEvent.click(
        await screen.findByRole("tab", { name: "Previous" }),
      );
      await userEvent.click(screen.getByLabelText(/^Include/));
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));
      expect(getPillTexts()).toEqual([
        "Created AtinPrevious 30 days or today",
        "Created AtexcludesThursday",
      ]);

      await editPill(0);
      expect(
        await screen.findByTestId("include-current-interval-option"),
      ).toBeChecked();
    });

    it("filters by empty values and ignores the case (metabase#14959)", async () => {
      const { getNewQuery } = await setup();

      await typeColumn("vendor", /Vendor$/);
      await typeText("empty");
      await userEvent.keyboard("{Enter}");
      expect(getFilterNames(getNewQuery(), 0)).toEqual(["Vendor is empty"]);

      await userEvent.click(
        within(screen.getByTestId("filter-pill")).getByText("empty"),
      );
      await pickOption("not empty");
      expect(getFilterNames(getNewQuery(), 0)).toEqual(["Vendor is not empty"]);

      await removePill(0);
      await typeColumn("rating", /Rating$/);
      await typeText("empty");
      await userEvent.keyboard("{Enter}");
      expect(getFilterNames(getNewQuery(), 0)).toEqual(["Rating is empty"]);

      await removePill(0);
      await typeColumn("vendor", /Vendor$/);
      await typeText("contains");
      await userEvent.keyboard("{Enter}");
      await typeText("MULLER");
      await userEvent.keyboard("{Enter}");
      const query = getNewQuery();
      const [filter] = Lib.filters(query, 0);
      expect(Lib.stringFilterParts(query, 0, filter)).toMatchObject({
        operator: "contains",
        values: ["MULLER"],
        options: { caseSensitive: false },
      });
    });

    it("edits date filters on a coerced column and on custom expressions (metabase#13235, QUE-2567)", async () => {
      const ordersFields = createOrdersTable().fields ?? [];
      const database = createSampleDatabase({
        tables: [
          createOrdersTable({
            fields: ordersFields.map((field) =>
              field.id === ORDERS.QUANTITY
                ? createOrdersQuantityField({
                    coercion_strategy: "Coercion/UNIXSeconds->DateTime",
                    effective_type: "type/DateTime",
                    semantic_type: null,
                  })
                : field,
            ),
          }),
          createPeopleTable(),
          createProductsTable(),
        ],
      });
      const state = createMockState({
        entities: createMockEntitiesState({ databases: [database] }),
      });
      const emptyQuery = Lib.createTestQuery(
        selectMetadataProvider(state, database.id),
        DEFAULT_TEST_QUERY,
      );
      const createdAt = columnFinder(
        emptyQuery,
        Lib.expressionableColumns(emptyQuery, 0),
      )("ORDERS", "CREATED_AT");
      const query = Lib.expression(
        Lib.expression(
          emptyQuery,
          0,
          "Foo",
          Lib.expressionClause("datetime-add", [createdAt, 5, "day"]),
        ),
        0,
        "Bar",
        Lib.expressionClause("datetime", ["2028-12-24"]),
      );
      const { getNewQuery } = await setup({ query, database, state });

      const columns = ["Foo", "Bar", "Quantity"];
      for (const column of columns) {
        await typeColumn(column.toLowerCase(), new RegExp(`${column}$`));
        await pickOption("Previous 12 months");
      }
      expect(getFilterNames(getNewQuery(), 0)).toHaveLength(3);

      for (const column of columns) {
        const pill = screen
          .getAllByTestId("filter-pill")
          .find((pill) => pill.textContent?.startsWith(column));
        await userEvent.click(
          within(checkNotNull(pill)).getByText("in previous 12 months"),
        );
        await pickOption("Previous 30 days");
      }
      expect(getPillTexts().toSorted()).toEqual([
        "Barin previous 30 days",
        "Fooin previous 30 days",
        "Quantityin previous 30 days",
      ]);
      expect(getFilterNames(getNewQuery(), 0)).toHaveLength(3);
    });

    it("loads the values of a model column again after the filter is dropped (metabase#34414)", async () => {
      const { state, query } = createModelSetup({
        column: CATEGORY_COLUMN,
        source: "model",
        hasFieldValues: "list",
      });
      await setup({ query, state });

      for (const attempt of [1, 2]) {
        await typeColumn("category", /Category$/);
        await userEvent.click(
          within(screen.getByRole("listbox")).getByText("is", { exact: true }),
        );
        for (const name of ["Doohickey", "Gadget", "Gizmo", "Widget"]) {
          expect(
            await screen.findByRole("option", { name }),
          ).toBeInTheDocument();
        }
        if (attempt === 1) {
          await userEvent.keyboard("{Escape}");
        }
      }
    });

    describe.each(REMAPPINGS)("$name (metabase#45063)", (remapping) => {
      it.each(REMAPPED_CASES)(
        "picks a value by its display value in a $source with $hasFieldValues values",
        async ({ source, hasFieldValues }) => {
          const { state, query } = createModelSetup({
            column: remapping,
            source,
            hasFieldValues,
          });
          const { fieldId, displayFieldId, value, label, searchText } =
            remapping;
          if (hasFieldValues === "list") {
            setupFieldValuesEndpoint(
              createMockFieldValues({
                field_id: fieldId,
                values: [[value, label]],
              }),
            );
          } else {
            setupFieldSearchValuesEndpoint(
              fieldId,
              displayFieldId,
              searchText,
              [[value, label]],
            );
            setupFieldSearchValuesEndpoint(fieldId, displayFieldId, undefined, [
              [value, label],
            ]);
          }
          setupRemappedFieldValueEndpoint(
            fieldId,
            displayFieldId,
            String(value),
            [value, label],
          );
          const { getNewQuery } = await setup({ query, state });

          const columnName = getColumnName(remapping, source);
          await focusBar();
          await typeText(columnName.toLowerCase());
          await userEvent.keyboard("{Enter}");
          await userEvent.click(
            within(screen.getByRole("listbox")).getByText("is", {
              exact: true,
            }),
          );
          if (hasFieldValues === "search") {
            await typeText(searchText);
          }
          await pickOption(label);
          await userEvent.keyboard("{Enter}");

          expect(getStageFilterValues(getNewQuery(), 0)).toEqual([[value]]);
          expect(getPillTexts()).toEqual([`${columnName}=${value}`]);

          await editPill(0);
          expect(
            await screen.findByRole("option", { name: label }),
          ).toBeChecked();
        },
      );
    });
  });

  it("replaces a filter of an OR group with a custom expression from its column list", async () => {
    const trackSimpleEvent = jest
      .spyOn(Analytics, "trackSimpleEvent")
      .mockClear();
    const query = createQuery();
    const findColumn = columnFinder(query, Lib.filterableColumns(query, 0));
    const greaterThan = (table: string, column: string, value: number) =>
      Lib.numberFilterClause({
        operator: ">",
        column: findColumn(table, column),
        values: [value],
      });
    const queryWithFilters = [
      greaterThan("ORDERS", "TOTAL", 5),
      Lib.expressionClause("or", [
        greaterThan("ORDERS", "TAX", 1),
        greaterThan("ORDERS", "DISCOUNT", 2),
      ]),
    ].reduce((query, filter) => Lib.filter(query, 0, filter), query);
    const { getNewQuery } = await setup({ query: queryWithFilters });

    await userEvent.click(
      within(screen.getAllByTestId("filter-pill")[2]).getByText("Discount"),
    );
    await userEvent.click(await screen.findByText("Custom expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(input).toHaveTextContent("[Discount] > 2"));
    await userEvent.clear(input);
    await userEvent.type(input, "[[Discount] > 3");
    await userEvent.tab();
    const button = screen.getByRole("button", { name: "Done" });
    await waitFor(() => expect(button).toBeEnabled());
    await userEvent.click(button);

    expect(getFilterNames(getNewQuery(), 0)).toEqual([
      "Total is greater than 5",
      "Tax is greater than 1 or Discount is greater than 3",
    ]);
    expect(trackSimpleEvent.mock.calls.map(([{ event }]) => event)).toEqual([
      "filter_bar_filter_edited",
    ]);
  });

  describe("custom expression editor", () => {
    const createOrdersQuery = (
      getFilters: (
        findColumn: (table: string, column: string) => Lib.ColumnMetadata,
      ) => Lib.Filterable[],
    ) => {
      const query = createQuery();
      const findColumn = columnFinder(query, Lib.filterableColumns(query, 0));
      return getFilters(findColumn).reduce(
        (query, filter) => Lib.filter(query, 0, filter),
        query,
      );
    };

    const greaterThan = (column: Lib.ColumnMetadata, value: number) =>
      Lib.numberFilterClause({ operator: ">", column, values: [value] });

    const clickColumnPart = (pillIndex: number, columnName: string) =>
      userEvent.click(
        within(screen.getAllByTestId("filter-pill")[pillIndex]).getByText(
          columnName,
        ),
      );

    const openFromColumnList = async (
      pillIndex: number,
      columnName: string,
    ) => {
      await clickColumnPart(pillIndex, columnName);
      await userEvent.click(await screen.findByText("Custom expression"));
    };

    const getFormulaInput = async (formula: string) => {
      const input = await screen.findByTestId("custom-expression-query-editor");
      await waitFor(() => expect(input).toHaveTextContent(formula));
      return input;
    };

    const replaceFormula = async (input: HTMLElement, formula: string) => {
      await userEvent.clear(input);
      await userEvent.type(input, formula);
    };

    const clickDone = async () => {
      const button = screen.getByRole("button", { name: "Done" });
      await waitFor(() => expect(button).toBeEnabled());
      await userEvent.click(button);
    };

    it.each([
      { operator: "=" as const, formula: "in([Quantity], 1, 2)" },
      { operator: "!=" as const, formula: "notIn([Quantity], 1, 2)" },
    ])(
      "opens a stored $operator filter with several values as one formula",
      async ({ operator, formula }) => {
        // stored queries write several values as one `=` or `!=` with more arguments
        const query = createOrdersQuery((findColumn) => [
          Lib.expressionClause(operator, [
            findColumn("ORDERS", "QUANTITY"),
            1,
            2,
          ]),
        ]);
        const { onChange } = await setup({ query });

        await openFromColumnList(0, "Quantity");
        await getFormulaInput(formula);
        await clickDone();

        expect(onChange).not.toHaveBeenCalled();
        expect(getPillTexts()).toHaveLength(1);
      },
    );

    it("keeps the formula when its filter is gone", async () => {
      const query = createOrdersQuery((findColumn) => [
        greaterThan(findColumn("ORDERS", "TOTAL"), 5),
      ]);
      const { onChange, sendQuery } = await setup({ query });

      await openFromColumnList(0, "Total");
      const input = await getFormulaInput("[Total] > 5");
      await replaceFormula(input, "[[Total] > 7");
      await sendQuery(createQuery());
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      expect(
        await screen.findByText(/The filter that you're editing has changed/),
      ).toBeInTheDocument();
      expect(input).toHaveTextContent("[Total] > 7");
      expect(onChange).not.toHaveBeenCalled();
    });

    it("keeps the formula when the stage of its filter is gone", async () => {
      const summarizedQuery = Lib.ensureFilterStage(createSummarizedQuery());
      const count = columnFinder(
        summarizedQuery,
        Lib.filterableColumns(summarizedQuery, 1),
      )(null, "count");
      const query = Lib.filter(summarizedQuery, 1, greaterThan(count, 5));
      const { onChange, sendQuery } = await setup({ query });

      await openFromColumnList(0, "Count");
      const input = await getFormulaInput("[Count] > 5");
      await replaceFormula(input, "[[Count] > 7");
      await sendQuery(createQuery());
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      // without its stage the formula no longer compiles, so Done reports it and writes nothing
      expect(input).toHaveTextContent("[Count] > 7");
      expect(onChange).not.toHaveBeenCalled();
    });

    it("keeps the formula when a column that it uses is gone", async () => {
      const plainQuery = createQuery();
      const total = columnFinder(
        plainQuery,
        Lib.expressionableColumns(plainQuery, 0),
      )("ORDERS", "TOTAL");
      const columnQuery = Lib.expression(
        plainQuery,
        0,
        "Extra",
        Lib.expressionClause("+", [total, 1]),
      );
      const extra = columnFinder(
        columnQuery,
        Lib.filterableColumns(columnQuery, 0),
      )(null, "Extra");
      const query = Lib.filter(columnQuery, 0, greaterThan(extra, 5));
      const { onChange, sendQuery } = await setup({ query });

      await openFromColumnList(0, "Extra");
      const input = await getFormulaInput("[Extra] > 5");
      await replaceFormula(input, "[[Extra] > 7");
      await sendQuery(plainQuery);

      expect(input).toHaveTextContent("[Extra] > 7");
      expect(getPillTexts()).toEqual([]);
      expect(onChange).not.toHaveBeenCalled();
    });

    it("returns to the column list of the same filter on Back", async () => {
      const query = createOrdersQuery((findColumn) => [
        greaterThan(findColumn("ORDERS", "TOTAL"), 5),
      ]);
      const { onChange } = await setup({ query });

      await openFromColumnList(0, "Total");
      await getFormulaInput("[Total] > 5");
      await userEvent.click(
        screen.getByRole("button", { name: "Back to the list of columns" }),
      );

      expect(await screen.findByText("Custom expression")).toBeInTheDocument();
      expect(
        screen.queryByTestId("custom-expression-query-editor"),
      ).not.toBeInTheDocument();
      expect(onChange).not.toHaveBeenCalled();
    });

    it("keeps the edited filter when the user keeps editing after a click on another filter", async () => {
      const query = createOrdersQuery((findColumn) => [
        greaterThan(findColumn("ORDERS", "TOTAL"), 5),
        greaterThan(findColumn("ORDERS", "TAX"), 1),
      ]);
      const { getNewQuery } = await setup({ query });

      await openFromColumnList(0, "Total");
      const input = await getFormulaInput("[Total] > 5");
      await replaceFormula(input, "[[Total] > 7");
      await clickColumnPart(1, "Tax");
      await userEvent.click(
        await screen.findByRole("button", { name: "Keep editing" }),
      );
      await clickDone();

      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Total is greater than 7",
        "Tax is greater than 1",
      ]);
    });

    it("runs the clicked removal once after the changed formula is discarded", async () => {
      const query = createOrdersQuery((findColumn) => [
        greaterThan(findColumn("ORDERS", "TOTAL"), 5),
        greaterThan(findColumn("ORDERS", "TAX"), 1),
      ]);
      const { getNewQuery, onChange } = await setup({ query });

      await openFromColumnList(0, "Total");
      const input = await getFormulaInput("[Total] > 5");
      await replaceFormula(input, "[[Total] > 7");
      const [, taxPill] = screen.getAllByTestId("filter-pill");
      await userEvent.click(
        within(taxPill).getByRole("button", { name: "Remove filter" }),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: "Discard changes" }),
      );

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Total is greater than 5",
      ]);
    });
  });
});
