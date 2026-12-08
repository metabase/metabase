import { EditorView } from "@codemirror/view";
import userEvent, { type UserEvent } from "@testing-library/user-event";
import { setPlatformAPI } from "echarts/core";
import fetchMock, { type CallLog } from "fetch-mock";
import { setupJestCanvasMock } from "jest-canvas-mock";

import { act, fireEvent, screen, waitFor, within } from "__support__/ui";
import { mockGetBoundingClientRect } from "__support__/utils";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  createOrdersCreatedAtDatasetColumn,
  createOrdersIdDatasetColumn,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { setup } from "./test-utils";

jest.unmock("@uiw/react-codemirror");

registerVisualizations();

beforeEach(() => {
  setPlatformAPI({
    measureText: (text: string, font?: string) => {
      const context = checkNotNull(
        document.createElement("canvas").getContext("2d"),
      );
      context.font = font ?? "12px sans-serif";
      return context.measureText(text);
    },
  });
});

afterEach(() => {
  jest.resetAllMocks();
  setupJestCanvasMock();
});

describe("new column shortcuts in the data view", () => {
  const SERIES_COLOR = "#F2A86F";
  const COMBINED_COLUMN_NAME = 'concat(Created At: Month, " ", Count)';
  const LINE_CARD = createMockCard({
    id: 3,
    name: "Orders by month",
    display: "line",
    dataset_query: Lib.toJsQuery(
      Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [{ type: "operator", operator: "count", args: [] }],
            breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
          },
        ],
      }),
    ),
    visualization_settings: {
      "graph.metrics": ["count"],
      "graph.dimensions": ["CREATED_AT"],
      // a setting that differs from the default, so that the chart shows
      // whether the saved settings were kept
      series_settings: { count: { color: SERIES_COLOR } },
    },
  });

  const CREATED_AT_MONTH_COLUMN = createOrdersCreatedAtDatasetColumn({
    display_name: "Created At: Month",
    source: "breakout",
    unit: "month",
    field_ref: ["field", ORDERS.CREATED_AT, { "temporal-unit": "month" }],
  });

  const COUNT_COLUMN = createMockColumn({
    name: "count",
    display_name: "Count",
    base_type: "type/BigInteger",
    effective_type: "type/BigInteger",
    semantic_type: "type/Quantity",
    source: "aggregation",
    field_ref: ["aggregation", 0],
  });

  const createExpressionColumn = (name: string, baseType: string) =>
    createMockColumn({
      id: undefined,
      table_id: undefined,
      name,
      display_name: name,
      base_type: baseType,
      effective_type: baseType,
      source: "fields",
      field_ref: ["expression", name],
    });

  const ROWS = [
    ["2026-01-01T00:00:00Z", 10],
    ["2026-02-01T00:00:00Z", 20],
    ["2026-03-01T00:00:00Z", 30],
  ];

  const LINE_DATASET = createMockDataset({
    data: createMockDatasetData({
      cols: [CREATED_AT_MONTH_COLUMN, COUNT_COLUMN],
      rows: ROWS,
    }),
    row_count: ROWS.length,
  });

  // the shortcuts add a stage, and the query processor returns the columns
  // of the first stage as fields of the second one
  const createSecondStageDataset = (
    expressionColumns: ReturnType<typeof createExpressionColumn>[],
    expressionValues: (rowIndex: number) => (string | number)[],
  ) =>
    createMockDataset({
      data: createMockDatasetData({
        cols: [
          {
            ...CREATED_AT_MONTH_COLUMN,
            source: "fields",
            field_ref: [
              "field",
              "CREATED_AT",
              { "base-type": "type/DateTime", "temporal-unit": "month" },
            ],
          },
          {
            ...COUNT_COLUMN,
            source: "fields",
            field_ref: ["field", "count", { "base-type": "type/BigInteger" }],
          },
          ...expressionColumns,
        ],
        rows: ROWS.map((row, index) => [...row, ...expressionValues(index)]),
      }),
      row_count: ROWS.length,
    });

  const getRunBodies = () =>
    fetchMock.callHistory
      .calls("path:/api/dataset", { method: "POST" })
      .map((call) => JSON.parse(String(call.options.body)));

  const isExtractRun = (body: string) =>
    body.includes('"get-year"') && !body.includes('"concat"');
  const isCombineRun = (body: string) =>
    body.includes('"get-year"') && body.includes('"concat"');

  mockGetBoundingClientRect({ width: 1000, height: 800 });

  let documentHiddenSpy: jest.SpyInstance | undefined;

  beforeEach(() => {
    // A finished run resets the favicon 3 seconds later, unless the page is
    // hidden. The steps here take longer than that, and the reset would
    // update the page outside of act().
    documentHiddenSpy = jest
      .spyOn(document, "hidden", "get")
      .mockReturnValue(true);
  });

  afterEach(() => {
    documentHiddenSpy?.mockRestore();
  });

  it("keeps a custom column's format and table position after editing its formula from the header", async () => {
    const originalName = "1 + 1";
    const updatedName = "1 + 2";
    const card = createMockCard({
      display: "table",
      dataset_query: Lib.toJsQuery(
        Lib.expression(
          Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
          -1,
          originalName,
          Lib.expressionClause("+", [1, 1]),
        ),
      ),
      visualization_settings: {
        "table.columns": [
          { name: originalName, enabled: true },
          { name: "ID", enabled: true },
        ],
        column_settings: {
          [getColumnKey({ name: originalName })]: { prefix: "£" },
        },
      },
    });
    const dataset = (name: string, value: number) =>
      createMockDataset({
        data: createMockDatasetData({
          cols: [
            createOrdersIdDatasetColumn(),
            createExpressionColumn(name, "type/Integer"),
          ],
          rows: [[1, value]],
        }),
        row_count: 1,
      });
    await setup({
      card,
      dataset: dataset(originalName, 2),
      database: createSampleDatabase({ auto_run_queries: true }),
    });
    fetchMock.modifyRoute("dataset-post", {
      response: dataset(updatedName, 3),
    });

    expect(await screen.findByText("£2")).toBeVisible();
    const header = screen.getByRole("columnheader", { name: originalName });
    const clickTarget = within(header).getByTestId("cell-data");
    fireEvent.mouseDown(clickTarget, { clientX: 0, clientY: 0 });
    fireEvent.mouseUp(clickTarget, { clientX: 0, clientY: 0 });
    await userEvent.click(await screen.findByText("Edit formula"));

    const editor = await screen.findByTestId("formula-editor");
    const view = EditorView.findFromDOM(
      await within(editor).findByRole("textbox"),
    );
    await waitFor(() => expect(view?.state.doc.toString()).toBe(originalName));
    if (view) {
      await act(async () => {
        view.dispatch({
          changes: { from: 0, to: view.state.doc.length, insert: updatedName },
          userEvent: "input.type",
        });
      });
    }
    await userEvent.click(
      within(editor).getByRole("button", { name: "Update" }),
    );

    expect(await screen.findByText("£3")).toBeVisible();
    const headers = screen.getAllByRole("columnheader", { name: /.+/ });
    expect(headers[0]).toHaveAccessibleName(updatedName);
    expect(headers[1]).toHaveAccessibleName("ID");
  });

  describe("renaming a formula from its column title", () => {
    const CUSTOM_COLUMN_NAME = "1 + 1";
    const AUTO_RUN_DATABASE = createSampleDatabase({ auto_run_queries: true });
    const MANUAL_RUN_DATABASE = createSampleDatabase({
      auto_run_queries: false,
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    /** Call after setup, which needs real timers for its first result. */
    const startFakeClock = () => {
      jest.useFakeTimers({ doNotFake: ["queueMicrotask"] });
      return userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    };

    const tick = (ms: number) =>
      act(async () => {
        jest.advanceTimersByTime(ms);
      });

    const getCustomColumnCard = () =>
      createMockCard({
        display: "table",
        dataset_query: Lib.toJsQuery(
          Lib.expression(
            Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
            -1,
            CUSTOM_COLUMN_NAME,
            Lib.expressionClause("+", [1, 1]),
          ),
        ),
        visualization_settings: {
          column_settings: {
            [getColumnKey({ name: CUSTOM_COLUMN_NAME })]: { prefix: "£" },
          },
        },
      });

    const getCustomColumnDataset = (name: string) =>
      createMockDataset({
        data: createMockDatasetData({
          cols: [
            createOrdersIdDatasetColumn(),
            createExpressionColumn(name, "type/Integer"),
          ],
          rows: [[1, 2]],
        }),
        row_count: 1,
      });

    const setupCustomColumn = async (
      nextName: string,
      database = AUTO_RUN_DATABASE,
    ) => {
      await setup({
        card: getCustomColumnCard(),
        dataset: getCustomColumnDataset(CUSTOM_COLUMN_NAME),
        database,
      });
      fetchMock.modifyRoute("dataset-post", {
        response: getCustomColumnDataset(nextName),
      });
      expect(await screen.findByText("£2")).toBeVisible();
    };

    const openHeaderTitleInput = async (user: UserEvent, name: string) => {
      const header = screen.getByRole("columnheader", { name });
      const clickTarget = within(header).getByTestId("cell-data");
      fireEvent.mouseDown(clickTarget, { clientX: 0, clientY: 0 });
      fireEvent.mouseUp(clickTarget, { clientX: 0, clientY: 0 });
      await user.click(
        within(await screen.findByTestId("click-actions-view")).getByRole(
          "button",
          { name: /gear icon/i },
        ),
      );
      return within(
        await screen.findByTestId("column-formatting-settings"),
      ).getByDisplayValue(name);
    };

    const openSidebarTitleInput = async (user: UserEvent, name: string) => {
      await user.click(screen.getByTestId("viz-settings-button"));
      await user.click(await screen.findByTestId(`${name}-settings-button`));
      return within(
        await screen.findByTestId("chart-settings-widget-popover-content"),
      ).getByDisplayValue(name);
    };

    const replaceText = async (
      user: UserEvent,
      input: HTMLElement,
      text: string,
    ) => {
      await user.clear(input);
      await user.type(input, text);
    };

    const openSummarySidebar = async (user: UserEvent) => {
      await user.click(
        within(screen.getByTestId("qb-header")).getByRole("button", {
          name: /Summarize/,
        }),
      );
      return screen.findByTestId("summary-sidebar");
    };

    const getChipLabels = (wellId: "values" | "columns") =>
      within(screen.getByTestId(`summary-well-${wellId}`))
        .queryAllByTestId("summary-well-item")
        .map((chip) => chip.textContent);

    const getExpressionNames = (body: {
      stages: { expressions?: [string, Record<string, string>][] }[];
    }) =>
      (body.stages[0].expressions ?? []).map(
        ([, options]) => options["lib/expression-name"],
      );

    const expectRenamedCustomColumn = async (
      runCount: number,
      title: string,
    ) => {
      await waitFor(() => expect(getRunBodies()).toHaveLength(runCount + 1));
      expect(getExpressionNames(getRunBodies()[runCount])).toEqual([title]);
      expect(
        await screen.findByRole("columnheader", { name: title }),
      ).toBeVisible();
      expect(await screen.findByText("£2")).toBeVisible();
    };

    /**
     * No run starts after the requests settle and the 400 ms title debounce passes. A title save
     * alone does not run the query, and one close renames the clause one time.
     */
    const expectNoLateRun = async (runCount: number) => {
      await act(() => fetchMock.callHistory.flush(true));
      await tick(1000);
      expect(getRunBodies()).toHaveLength(runCount);
    };

    it("renames a custom column to the title set in its header formatting once the popover closes", async () => {
      const title = "Two";
      await setupCustomColumn(title);
      const user = userEvent.setup();
      const runCount = getRunBodies().length;

      const titleInput = await openHeaderTitleInput(user, CUSTOM_COLUMN_NAME);
      await replaceText(user, titleInput, title);
      await user.tab();

      expect(
        await screen.findByRole("columnheader", { name: title }),
      ).toBeVisible();
      expect(getRunBodies()).toHaveLength(runCount);

      await user.click(screen.getByTestId("head-crumbs-container"));

      await expectRenamedCustomColumn(runCount, title);
      const summarySidebar = await openSummarySidebar(user);
      expect(await within(summarySidebar).findByText(title)).toBeVisible();
      expect(
        within(summarySidebar).queryByText(CUSTOM_COLUMN_NAME),
      ).not.toBeInTheDocument();
    });

    it("renames a custom column once, to the title typed right before the popover closes", async () => {
      const title = "Two more";
      await setupCustomColumn(title);
      const user = startFakeClock();
      const runCount = getRunBodies().length;

      const titleInput = await openHeaderTitleInput(user, CUSTOM_COLUMN_NAME);
      await replaceText(user, titleInput, "Two");
      await tick(400);
      expect(screen.getByRole("columnheader", { name: "Two" })).toBeVisible();
      await user.type(titleInput, " more");
      expect(
        screen.queryByRole("columnheader", { name: title }),
      ).not.toBeInTheDocument();
      await user.keyboard("{Escape}");

      await expectRenamedCustomColumn(runCount, title);
      await expectNoLateRun(runCount + 1);
    });

    it("renames a custom column from the visualization settings only once its settings close", async () => {
      const title = "Two";
      await setupCustomColumn(title);
      const user = startFakeClock();
      const runCount = getRunBodies().length;

      const titleInput = await openSidebarTitleInput(user, CUSTOM_COLUMN_NAME);
      await replaceText(user, titleInput, title);
      await tick(400);
      expect(screen.getByRole("columnheader", { name: title })).toBeVisible();
      await expectNoLateRun(runCount);

      await user.keyboard("{Escape}");

      await expectRenamedCustomColumn(runCount, title);
      await expectNoLateRun(runCount + 1);
    });

    it("renames a custom column when the visualization settings close with a title that is not saved yet", async () => {
      const title = "Two";
      await setupCustomColumn(title);
      const user = startFakeClock();
      const runCount = getRunBodies().length;

      const titleInput = await openSidebarTitleInput(user, CUSTOM_COLUMN_NAME);
      await replaceText(user, titleInput, title);
      expect(
        screen.queryByRole("columnheader", { name: title }),
      ).not.toBeInTheDocument();
      // A click without a pointer press does not close the popover first, so the title is not saved yet
      fireEvent.click(screen.getByRole("button", { name: "Done" }));

      await expectRenamedCustomColumn(runCount, title);
      await expectNoLateRun(runCount + 1);
    });

    it("renames a custom column when the settings of another column open in the visualization settings", async () => {
      const title = "Two";
      await setupCustomColumn(title);
      const user = startFakeClock();
      const runCount = getRunBodies().length;

      const titleInput = await openSidebarTitleInput(user, CUSTOM_COLUMN_NAME);
      await replaceText(user, titleInput, title);
      await user.tab();
      // A click without a pointer press does not close the open settings first
      fireEvent.click(screen.getByTestId("ID-settings-button"));

      await expectRenamedCustomColumn(runCount, title);
      await expectNoLateRun(runCount + 1);
      expect(
        within(
          screen.getByTestId("chart-settings-widget-popover-content"),
        ).getByDisplayValue("ID"),
      ).toBeVisible();
    });

    it("keeps the title as a display setting on a database that does not run queries automatically", async () => {
      const title = "Two";
      await setupCustomColumn(title, MANUAL_RUN_DATABASE);
      const user = userEvent.setup();

      const titleInput = await openHeaderTitleInput(user, CUSTOM_COLUMN_NAME);
      await replaceText(user, titleInput, title);
      await user.keyboard("{Escape}");
      await waitFor(() =>
        expect(
          screen.queryByTestId("column-formatting-settings"),
        ).not.toBeInTheDocument(),
      );

      expect(screen.getByRole("columnheader", { name: title })).toBeVisible();
      expect(screen.getByText("£2")).toBeVisible();
    });

    it("renames a Group by formula in the summary sidebar, which still removes the formula with its chip", async () => {
      const formulaName = "Total + 1";
      const title = "Bigger total";
      const groupedDataset = (name: string) =>
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              {
                ...createExpressionColumn(name, "type/Float"),
                source: "breakout",
              },
              COUNT_COLUMN,
            ],
            rows: [[11, 1]],
          }),
          row_count: 1,
        });
      const countDataset = createMockDataset({
        data: createMockDatasetData({ cols: [COUNT_COLUMN], rows: [[1]] }),
        row_count: 1,
      });
      await setup({
        card: createMockCard({
          display: "table",
          dataset_query: Lib.toJsQuery(
            Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
          ),
        }),
        dataset: createMockDataset({
          data: createMockDatasetData({
            cols: [createOrdersIdDatasetColumn()],
            rows: [[1]],
          }),
          row_count: 1,
        }),
        database: AUTO_RUN_DATABASE,
      });
      fetchMock.modifyRoute("dataset-post", {
        response: (call: CallLog) => {
          const [name] = getExpressionNames(
            JSON.parse(String(call.options.body)),
          );
          return name ? groupedDataset(name) : countDataset;
        },
      });
      const user = userEvent.setup();

      await openSummarySidebar(user);
      fireEvent.change(
        screen.getByRole("textbox", { name: "Add a grouping by name" }),
        { target: { value: "=[Total] + 1" } },
      );
      await screen.findByRole("textbox", { name: "Formula" });
      await user.click(
        within(screen.getByTestId("formula-editor")).getByRole("button", {
          name: "Add",
        }),
      );
      expect(
        await screen.findByRole("columnheader", { name: formulaName }),
      ).toBeVisible();
      expect(getChipLabels("columns")).toEqual([formulaName]);

      const titleInput = await openHeaderTitleInput(user, formulaName);
      await replaceText(user, titleInput, title);
      await user.keyboard("{Escape}");

      expect(
        await screen.findByRole("columnheader", { name: title }),
      ).toBeVisible();
      expect(getChipLabels("columns")).toEqual([title]);

      const runCount = getRunBodies().length;
      await user.click(screen.getByRole("button", { name: `Remove ${title}` }));

      await waitFor(() => expect(getRunBodies()).toHaveLength(runCount + 1));
      expect(getExpressionNames(getRunBodies()[runCount])).toEqual([]);
    });

    it("renames a Summarize by formula to the title set in its header formatting", async () => {
      const title = "Average ticket";
      const summaryQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            aggregations: [
              {
                type: "operator",
                operator: "sum",
                args: [{ type: "column", name: "TOTAL" }],
              },
            ],
          },
        ],
      });
      const [aggregation] = Lib.aggregations(summaryQuery, -1);
      const query = Lib.replaceClause(
        summaryQuery,
        -1,
        aggregation,
        Lib.withExpressionName(aggregation, "Total sum"),
      );
      const dataset = (name: string) => {
        const [column] = Lib.returnedColumns(query, -1);
        return createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockColumn({
                name: Lib.displayInfo(query, -1, column).name,
                display_name: name,
                base_type: "type/Float",
                source: "aggregation",
                field_ref: ["aggregation", 0],
              }),
            ],
            rows: [[100]],
          }),
          row_count: 1,
        });
      };
      await setup({
        card: createMockCard({
          display: "table",
          dataset_query: Lib.toJsQuery(query),
        }),
        dataset: dataset("Total sum"),
        database: AUTO_RUN_DATABASE,
      });
      fetchMock.modifyRoute("dataset-post", { response: dataset(title) });
      const user = userEvent.setup();
      const runCount = getRunBodies().length;

      const titleInput = await openHeaderTitleInput(user, "Total sum");
      await replaceText(user, titleInput, title);
      await user.keyboard("{Escape}");

      await waitFor(() => expect(getRunBodies()).toHaveLength(runCount + 1));
      expect(
        await screen.findByRole("columnheader", { name: title }),
      ).toBeVisible();
      await openSummarySidebar(user);
      expect(getChipLabels("values")).toEqual([title]);
    });
  });

  it("should keep the chart settings after adding columns from the data view (metabase#43294)", async () => {
    await setup({
      card: LINE_CARD,
      dataset: LINE_DATASET,
      // The formula bar runs a new column only on a database that runs queries as they change
      database: createSampleDatabase({ auto_run_queries: true }),
    });
    const yearColumn = createExpressionColumn("Year", "type/Integer");
    const combinedColumn = createExpressionColumn(
      COMBINED_COLUMN_NAME,
      "type/Text",
    );
    fetchMock.modifyRoute("dataset-post", {
      response: (call: CallLog) => {
        const body = String(call.options.body);
        if (isCombineRun(body)) {
          return createSecondStageDataset(
            [yearColumn, combinedColumn],
            (index) => [2026, `${ROWS[index][0]} ${ROWS[index][1]}`],
          );
        }
        if (isExtractRun(body)) {
          return createSecondStageDataset([yearColumn], () => [2026]);
        }
        return { status: 400, body: { message: "unexpected query" } };
      },
    });

    await userEvent.click(screen.getByLabelText("Switch to data"));

    const createdAtHeader = await screen.findByRole("columnheader", {
      name: "Created At: Month",
    });
    const headerClickTarget = within(createdAtHeader).getByTestId("cell-data");
    fireEvent.mouseDown(headerClickTarget, { clientX: 0, clientY: 0 });
    fireEvent.mouseUp(headerClickTarget, { clientX: 0, clientY: 0 });
    await userEvent.click(await screen.findByText("Extract day, month…"));
    await userEvent.click(await screen.findByText("Year"));

    expect(
      await screen.findByRole("columnheader", { name: "Year" }),
    ).toBeInTheDocument();
    expect(getRunBodies()).toHaveLength(1);
    expect(getRunBodies()[0]).toMatchObject({
      stages: [
        {
          "source-table": ORDERS_ID,
          aggregation: [["count", expect.anything()]],
          breakout: [
            [
              "field",
              expect.objectContaining({ "temporal-unit": "month" }),
              ORDERS.CREATED_AT,
            ],
          ],
        },
        {
          expressions: [
            [
              "get-year",
              { "lib/expression-name": "Year" },
              [
                "field",
                expect.objectContaining({
                  "inherited-temporal-unit": "month",
                }),
                "CREATED_AT",
              ],
            ],
          ],
        },
      ],
    });

    await userEvent.click(screen.getByRole("button", { name: "Add column" }));
    const formulaEditor = await screen.findByTestId("formula-editor");
    const formulaTextbox = await within(formulaEditor).findByRole("textbox");
    const formulaView = EditorView.findFromDOM(formulaTextbox);
    expect(formulaView).not.toBeNull();
    if (formulaView) {
      const formula = 'concat([Created At: Month], " ", [Count])';
      await act(async () => {
        formulaView.dispatch({
          changes: { from: 0, insert: formula },
          selection: { anchor: formula.length },
          userEvent: "input.type",
        });
      });
    }
    await userEvent.click(
      within(formulaEditor).getByRole("button", { name: "Add column" }),
    );

    expect(
      await screen.findByRole("columnheader", {
        name: COMBINED_COLUMN_NAME,
      }),
    ).toBeInTheDocument();
    expect(getRunBodies()).toHaveLength(2);
    expect(getRunBodies()[1]).toMatchObject({
      stages: [
        { "source-table": ORDERS_ID },
        {
          expressions: [
            ["get-year", { "lib/expression-name": "Year" }, expect.anything()],
            [
              "concat",
              {
                "lib/expression-name": COMBINED_COLUMN_NAME,
              },
              ["field", expect.anything(), "CREATED_AT"],
              " ",
              ["field", expect.anything(), "count"],
            ],
          ],
        },
      ],
    });

    await userEvent.click(screen.getByLabelText("Switch to visualization"));
    await waitFor(() =>
      expect(screen.getByDisplayValue("visualization")).toBeChecked(),
    );
    const chart = await screen.findByTestId("chart-container");
    await waitFor(() =>
      expect(within(chart).getByText("Count")).toBeInTheDocument(),
    );
    expect(within(chart).getByText("Created At: Month")).toBeInTheDocument();
    const seriesStrokes = Array.from(
      // eslint-disable-next-line testing-library/no-node-access -- ECharts draws the series line as SVG paths, with no role or label
      chart.querySelectorAll("path"),
      (path) => path.getAttribute("stroke"),
    );
    expect(seriesStrokes).toContain(SERIES_COLOR);
  });
});
