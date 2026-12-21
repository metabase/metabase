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
import { selectMetadataProvider } from "metabase/metadata-store";
import type { State } from "metabase/redux/store";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, columnFinder } from "metabase-lib/test-helpers";
import type { Database, Dataset, FieldValuesType } from "metabase-types/api";
import {
  createMockDataset,
  createMockFieldDimension,
  createMockFieldValues,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  PEOPLE,
  PRODUCTS,
  PRODUCT_CATEGORY_VALUES,
  createOrdersProductIdField,
  createOrdersTable,
  createPeopleTable,
  createProductsTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  createQuery,
  createQueryWithCoordinateFilter,
  createQueryWithExcludeDateFilter,
  createQueryWithNumberFilter,
  createQueryWithSpecificDateFilter,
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
    return <QueryFilterBar query={filterQuery} onChange={handleChange} />;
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
      const { onChange, getNewQuery } = await setup();
      await goToValues("email", "is");

      expect(screen.getByText(/^Search by .*Email$/)).toBeInTheDocument();

      await typeText("bob");
      await userEvent.click(await getValueOption("bobby@example.com"));
      await userEvent.keyboard("{Enter}");

      expect(onChange).toHaveBeenCalledTimes(1);
      expect(getFilterValues(getNewQuery())).toEqual([["bobby@example.com"]]);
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

      const slider = await screen.findByRole("slider");
      expect(slider).toHaveAttribute("aria-valuemin", "0");
      expect(slider).toHaveAttribute("aria-valuemax", "20");
    });

    it("moves the slider to the typed value", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("tax", "greater than");
      await screen.findByRole("slider");

      await typeText("15");

      expect(screen.getByRole("slider")).toHaveAttribute("aria-valuenow", "15");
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
        expect(screen.getByRole("slider")).toHaveAttribute(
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
      expect(screen.getByRole("slider")).toHaveAttribute("aria-valuenow", "10");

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

    it("shows two thumbs for a range", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("tax", "between");

      expect(await screen.findAllByRole("slider")).toHaveLength(2);
    });

    it("shows a slider for a number column with a list of values", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("quantity", "=");

      expect(await screen.findByRole("slider")).toBeInTheDocument();
      expect(screen.queryByRole("option")).not.toBeInTheDocument();
    });

    it("shows no slider for a foreign key", async () => {
      setupHistogram();
      await setup({ query: createAutoRunQuery() });
      await goToValues("product id", "greater than");

      expect(screen.queryByRole("slider")).not.toBeInTheDocument();
      expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
    });

    it("shows no slider without stats", async () => {
      setupHistogram();
      const { getNewQuery } = await setup();
      await goToValues("tax", "greater than");
      await typeText("5");
      await userEvent.keyboard("{Enter}");

      expect(screen.queryByRole("slider")).not.toBeInTheDocument();
      expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
      expect(getFilterNames(getNewQuery(), 0)).toEqual([
        "Tax is greater than 5",
      ]);
    });
  });
});
