import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { setupDatabaseEndpoints } from "__support__/server-mocks";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as FormulaEditor from "metabase/querying/components/FormulaEditor";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { createMockNotebookStep } from "../../test-utils";
import type { NotebookQueryUpdateOptions } from "../../types";
import { NotebookEditorProvider } from "../NotebookEditorProvider";

import { ExpressionStep } from "./ExpressionStep";

type SetupOpts = {
  query?: Lib.Query;
  stageIndex?: number;
  isLastOpened?: boolean;
  readOnly?: boolean;
};

function setup({
  query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  stageIndex = 0,
  isLastOpened = false,
  readOnly = false,
}: SetupOpts = {}) {
  const onQueryChange = jest.fn<
    void,
    [Lib.Query, NotebookQueryUpdateOptions | undefined]
  >();
  setupDatabaseEndpoints(createSampleDatabase());

  // feeds each updated query back into the step, as the notebook does
  function ExpressionStepWithQueryUpdates() {
    const [currentQuery, setCurrentQuery] = useState(query);
    const step = createMockNotebookStep({
      type: "expression",
      query: currentQuery,
      stageIndex,
    });

    const handleUpdateQuery = async (
      nextQuery: Lib.Query,
      options?: NotebookQueryUpdateOptions,
    ) => {
      setCurrentQuery(nextQuery);
      onQueryChange(nextQuery, options);
    };

    return (
      <ExpressionStep
        step={step}
        color="text-disabled"
        stageIndex={step.stageIndex}
        query={step.query}
        updateQuery={handleUpdateQuery}
        isLastOpened={isLastOpened}
        readOnly={readOnly}
        reportTimezone="UTC"
      />
    );
  }

  renderWithProviders(
    <NotebookEditorProvider>
      <ExpressionStepWithQueryUpdates />
    </NotebookEditorProvider>,
  );

  function getRecentQuery(): Lib.Query {
    expect(onQueryChange).toHaveBeenCalled();
    const [recentQuery] = checkNotNull(onQueryChange.mock.lastCall);
    return recentQuery;
  }

  function getRecentExpressionNames(): string[] {
    const recentQuery = getRecentQuery();
    return Lib.expressions(recentQuery, 0).map(
      (expression) => Lib.displayInfo(recentQuery, 0, expression).displayName,
    );
  }

  return { onQueryChange, getRecentQuery, getRecentExpressionNames };
}

async function runAndApply(formula: string) {
  const input = await screen.findByTestId("custom-expression-query-editor");
  await userEvent.clear(input);
  await userEvent.type(input, formula);
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
  await userEvent.click(await screen.findByRole("button", { name: "Done" }));
  await waitFor(() =>
    expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
  );
}

async function renameExpression(name: string, nextName: string) {
  await userEvent.dblClick(screen.getByText(name));
  const input = await screen.findByRole("textbox", { name: `Rename ${name}` });
  await userEvent.clear(input);
  await userEvent.type(input, `${nextName}{Enter}`);
}

function getPill(name: string) {
  return screen.getByRole("group", { name });
}

function getAddButton() {
  return screen.getByRole("button", { name: "Add a custom column" });
}

function queryAddButton() {
  return screen.queryByRole("button", { name: "Add a custom column" });
}

async function addExpression(formula: string) {
  await userEvent.click(getAddButton());
  await runAndApply(formula);
}

function createOrdersQueryWithExpression(name: string) {
  return createOrdersQueryWithExpressions([name]);
}

function createOrdersQueryWithExpressions(names: string[]) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: names.map((name) => ({
          name,
          value: {
            type: "operator",
            operator: "+",
            args: [
              { type: "literal", value: 1 },
              { type: "literal", value: 1 },
            ],
          },
        })),
      },
    ],
  });
}

function createProductsQueryWithExpressionReferences() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: PRODUCTS_ID },
        expressions: [
          { name: "Foo", value: { type: "column", name: "PRICE" } },
          { name: "Bar", value: { type: "column", name: "Foo" } },
          { name: "Quu", value: { type: "column", name: "Bar" } },
        ],
      },
    ],
  });
}

function createProductsQueryWithCompoundReferences() {
  const doubled = (name: string) => ({
    type: "operator" as const,
    operator: "*" as const,
    args: [
      { type: "column" as const, name },
      { type: "literal" as const, value: 2 },
    ],
  });
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: PRODUCTS_ID },
        expressions: [
          { name: "Foo", value: { type: "column", name: "PRICE" } },
          { name: "Bar", value: doubled("Foo") },
          { name: "Quu", value: doubled("Bar") },
        ],
      },
    ],
  });
}

function createProductsQueryWithInExpression() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: PRODUCTS_ID },
        expressions: [
          {
            name: "Price plus one",
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "column", name: "PRICE" },
                { type: "literal", value: 1 },
              ],
            },
          },
          {
            name: "InColumn",
            value: {
              type: "operator",
              operator: "in",
              args: [
                { type: "literal", value: "Gadget" },
                { type: "column", name: "VENDOR" },
                { type: "column", name: "CATEGORY" },
              ],
            },
          },
        ],
      },
    ],
  });
}

describe("Notebook Editor > Expression Step", () => {
  it("should add a custom column named after its formula", async () => {
    const { getRecentExpressionNames } = setup();

    await addExpression("1 + 1");

    expect(getRecentExpressionNames()).toEqual(["1 + 1"]);
    expect(screen.getByText("1 + 1")).toBeInTheDocument();
  });

  it("should open the editor for a new column when the step is the last one opened", async () => {
    setup({ isLastOpened: true });

    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toBeInTheDocument();
    expect(screen.getByText("Untitled")).toBeInTheDocument();
  });

  it("should keep a custom name when the formula changes", async () => {
    const { getRecentQuery, getRecentExpressionNames } = setup({
      query: createOrdersQueryWithExpression("old name"),
    });

    await userEvent.click(screen.getByText("old name"));
    await runAndApply("2 + 2");

    expect(getRecentExpressionNames()).toEqual(["old name"]);
    const recentQuery = getRecentQuery();
    const [expression] = Lib.expressions(recentQuery, 0);
    expect(Lib.expressionParts(recentQuery, 0, expression)).toMatchObject({
      operator: "+",
      args: [2, 2],
    });
  });

  it("should rename the custom columns whose names are made from the formula of a renamed custom column", async () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [
            {
              name: "Total + 1",
              value: {
                type: "operator",
                operator: "+",
                args: [
                  { type: "column", name: "TOTAL" },
                  { type: "literal", value: 1 },
                ],
              },
            },
            {
              name: "Total + 1 * 2",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "Total + 1" },
                  { type: "literal", value: 2 },
                ],
              },
            },
            {
              name: "Doubled",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "Total + 1" },
                  { type: "literal", value: 2 },
                ],
              },
            },
          ],
        },
      ],
    });
    const { getRecentExpressionNames, onQueryChange } = setup({ query });

    await renameExpression("Total + 1", "Base");

    await waitFor(() => {
      expect(getRecentExpressionNames()).toEqual([
        "Base",
        "Base * 2",
        "Doubled",
      ]);
    });
    expect(onQueryChange.mock.lastCall?.[1]).toEqual({
      isInPlaceColumnChange: true,
    });
  });

  it("should keep a renamed custom column when renaming the other custom columns fails", async () => {
    jest
      .spyOn(FormulaEditor, "renameDependentFormulas")
      .mockRejectedValue(new Error("chunk failure"));
    const consoleError = jest
      .spyOn(console, "error")
      .mockImplementation(() => undefined);
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          expressions: [
            {
              name: "Total + 1",
              value: {
                type: "operator",
                operator: "+",
                args: [
                  { type: "column", name: "TOTAL" },
                  { type: "literal", value: 1 },
                ],
              },
            },
            {
              name: "Total + 1 * 2",
              value: {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "Total + 1" },
                  { type: "literal", value: 2 },
                ],
              },
            },
          ],
        },
      ],
    });
    const { getRecentExpressionNames } = setup({ query });

    await renameExpression("Total + 1", "Base");

    await waitFor(() => {
      expect(getRecentExpressionNames()).toEqual(["Base", "Total + 1 * 2"]);
    });
    expect(consoleError).toHaveBeenCalledWith(new Error("chunk failure"));
    jest.restoreAllMocks();
  });

  it("should rename a column named after its formula when the formula changes", async () => {
    const { getRecentExpressionNames } = setup({
      query: createOrdersQueryWithExpression("1 + 1"),
    });

    await userEvent.click(screen.getByText("1 + 1"));
    await runAndApply("2 + 2");

    expect(getRecentExpressionNames()).toEqual(["2 + 2"]);
  });

  it("should remove a custom column", async () => {
    const { getRecentQuery } = setup({
      query: createOrdersQueryWithExpression("expression name"),
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Remove expression name" }),
    );

    expect(Lib.expressions(getRecentQuery(), 0)).toHaveLength(0);
  });

  it("should ask before a removal that merges the empty first stage into the step of a changed column", async () => {
    const query = Lib.appendStage(
      Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    );
    const onePlusOne = () => Lib.expressionClause("+", [1, 1]);
    const withFirst = Lib.expression(query, 1, "first", onePlusOne());
    const { onQueryChange } = setup({
      query: Lib.expression(withFirst, 1, "second", onePlusOne()),
      stageIndex: 1,
    });

    await userEvent.click(screen.getByText("second"));
    const editor = await screen.findByTestId("custom-expression-query-editor");
    await userEvent.type(editor, " + 2");
    await userEvent.click(screen.getByRole("button", { name: "Remove first" }));
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    expect(onQueryChange).not.toHaveBeenCalled();
    expect(editor).toBeInTheDocument();
    expect(editor).toHaveValue("1 + 1 + 2");
  });

  it("should ask before a removal that merges the empty first stage into the step of a changed new column", async () => {
    const query = Lib.appendStage(
      Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    );
    const onePlusOne = () => Lib.expressionClause("+", [1, 1]);
    const withFirst = Lib.expression(query, 1, "first", onePlusOne());
    const { onQueryChange } = setup({
      query: Lib.expression(withFirst, 1, "second", onePlusOne()),
      stageIndex: 1,
    });

    await userEvent.click(getAddButton());
    const editor = await screen.findByTestId("custom-expression-query-editor");
    await userEvent.type(editor, "3 + 4");
    await userEvent.click(screen.getByRole("button", { name: "Remove first" }));
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    expect(onQueryChange).not.toHaveBeenCalled();
    expect(editor).toBeInTheDocument();
    expect(editor).toHaveValue("3 + 4");
  });

  it("should handle expressions named as existing columns (metabase#39508)", async () => {
    const { getRecentExpressionNames } = setup();

    await addExpression("[[Total]");

    expect(getRecentExpressionNames()).toEqual(["Total (1)"]);
  });

  it("should append indexes to duplicate custom expression names (metabase#12104)", async () => {
    const { getRecentExpressionNames } = setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
      }),
    });

    await addExpression("1 + 1");
    await addExpression("1 + 1");
    await addExpression("1 + 1");

    expect(getRecentExpressionNames()).toEqual([
      "1 + 1",
      "1 + 1 (1)",
      "1 + 1 (2)",
    ]);
    expect(screen.getByText("1 + 1 (2)")).toBeInTheDocument();
  });

  it.each([
    ["Foo", "[Price]"],
    ["Bar", "[Foo]"],
    ["Quu", "[Bar]"],
  ])(
    "should open the %s expression that references another column with its own formula",
    async (expressionName, expectedFormula) => {
      setup({ query: createProductsQueryWithExpressionReferences() });

      await userEvent.click(screen.getByText(expressionName));

      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue(expectedFormula);
    },
  );

  it("should replace an `in` custom column with `notIn` in place, keeping its name", async () => {
    const { getRecentQuery, getRecentExpressionNames } = setup({
      query: createProductsQueryWithInExpression(),
    });

    await userEvent.click(screen.getByText("InColumn"));
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue('in("Gadget", [Vendor], [Category])');
    await runAndApply('notIn("Gadget", [[Vendor], [[Category])');

    expect(getRecentExpressionNames()).toEqual(["Price plus one", "InColumn"]);
    const recentQuery = getRecentQuery();
    const [otherExpression, inColumnExpression] = Lib.expressions(
      recentQuery,
      0,
    );
    expect(
      Lib.expressionParts(recentQuery, 0, inColumnExpression),
    ).toMatchObject({
      operator: "not-in",
      args: ["Gadget", expect.anything(), expect.anything()],
    });
    expect(Lib.expressionParts(recentQuery, 0, otherExpression)).toMatchObject({
      operator: "+",
      args: [expect.anything(), 1],
    });
  });

  describe("renaming", () => {
    it("should rename a column on double-click, and keep the formulas that use it working", async () => {
      const { getRecentExpressionNames } = setup({
        query: createProductsQueryWithCompoundReferences(),
      });

      await renameExpression("Foo", "Base price");

      expect(getRecentExpressionNames()).toEqual(["Base price", "Bar", "Quu"]);
      await userEvent.click(screen.getByText("Bar"));
      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue("[Base price] * 2");
    });

    it("should start renaming with the caret after the name", async () => {
      const { getRecentExpressionNames } = setup({
        query: createOrdersQueryWithExpression("old name"),
      });

      await userEvent.dblClick(screen.getByText("old name"));
      await userEvent.keyboard(" 2{Enter}");

      expect(getRecentExpressionNames()).toEqual(["old name 2"]);
    });

    it("should rename with F2, and return the focus to the column", async () => {
      const { getRecentExpressionNames } = setup({
        query: createOrdersQueryWithExpression("old name"),
      });

      getPill("old name").focus();
      await userEvent.keyboard("{F2}");
      const input = screen.getByRole("textbox", { name: "Rename old name" });
      expect(input).toHaveFocus();
      await userEvent.clear(input);
      await userEvent.type(input, "new name{Enter}");

      expect(getRecentExpressionNames()).toEqual(["new name"]);
      expect(getPill("new name")).toHaveFocus();
    });

    it("should rename with F2 on the remove button of the column", async () => {
      setup({ query: createOrdersQueryWithExpression("old name") });

      screen.getByRole("button", { name: "Remove old name" }).focus();
      await userEvent.keyboard("{F2}");

      expect(
        screen.getByRole("textbox", { name: "Rename old name" }),
      ).toHaveFocus();
    });

    it.each([
      ["Escape drops the new name", "new name{Escape}"],
      ["an empty name keeps the old one", "{Enter}"],
    ])("should keep the name when %s", async (_, keys) => {
      const { onQueryChange } = setup({
        query: createOrdersQueryWithExpression("old name"),
      });

      await userEvent.dblClick(screen.getByText("old name"));
      const input = screen.getByRole("textbox", { name: "Rename old name" });
      await userEvent.clear(input);
      await userEvent.type(input, keys);

      expect(onQueryChange).not.toHaveBeenCalled();
      expect(getPill("old name")).toHaveFocus();
    });

    it("should keep a changed name when the name field loses the focus", async () => {
      const { getRecentExpressionNames } = setup({
        query: createOrdersQueryWithExpression("old name"),
      });

      await userEvent.dblClick(screen.getByText("old name"));
      await userEvent.keyboard(" 2");
      await userEvent.click(document.body);

      expect(getRecentExpressionNames()).toEqual(["old name 2"]);
    });

    it("should remove a column while its name is being changed, without renaming the next column", async () => {
      const { getRecentExpressionNames } = setup({
        query: createOrdersQueryWithExpressions(["first", "second"]),
      });

      await userEvent.dblClick(screen.getByText("first"));
      await userEvent.keyboard(" 2");
      await userEvent.click(
        screen.getByRole("button", { name: "Remove first" }),
      );
      expect(getRecentExpressionNames()).toEqual(["second"]);

      await userEvent.click(document.body);
      expect(getRecentExpressionNames()).toEqual(["second"]);
    });

    it.each([
      ["second", "first", ["second 2", "third"]],
      ["first", "third", ["first 2", "second"]],
    ])(
      "should rename %s and remove %s when the other column is removed during the rename",
      async (renamedName, removedName, expectedNames) => {
        const { getRecentExpressionNames } = setup({
          query: createOrdersQueryWithExpressions(["first", "second", "third"]),
        });

        await userEvent.dblClick(screen.getByText(renamedName));
        await userEvent.keyboard(" 2");
        await userEvent.click(
          screen.getByRole("button", { name: `Remove ${removedName}` }),
        );
        expect(getRecentExpressionNames()).toEqual(expectedNames);

        await userEvent.click(document.body);
        expect(getRecentExpressionNames()).toEqual(expectedNames);
      },
    );

    it("should keep a new name when the formula changes later", async () => {
      const { getRecentExpressionNames } = setup({
        query: createOrdersQueryWithExpression("1 + 1"),
      });

      await renameExpression("1 + 1", "Two");
      await userEvent.click(screen.getByText("Two"));
      await runAndApply("2 + 2");

      expect(getRecentExpressionNames()).toEqual(["Two"]);
    });

    it("should name a new column before Done without changing the query", async () => {
      const { onQueryChange, getRecentExpressionNames } = setup();

      await userEvent.click(getAddButton());
      await renameExpression("Untitled", "My column");
      expect(onQueryChange).not.toHaveBeenCalled();
      expect(getPill("My column")).toBeInTheDocument();

      await runAndApply("1 + 1");

      expect(getRecentExpressionNames()).toEqual(["My column"]);
    });

    it("should drop the name of a new column on Cancel", async () => {
      const { onQueryChange } = setup();

      await userEvent.click(getAddButton());
      await renameExpression("Untitled", "My column");
      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

      expect(onQueryChange).not.toHaveBeenCalled();
      expect(screen.queryByText("My column")).not.toBeInTheDocument();
    });

    it("should ask before a new column that only has a name is discarded", async () => {
      setup({ query: createOrdersQueryWithExpression("old name") });

      await userEvent.click(getAddButton());
      await renameExpression("Untitled", "My column");
      await userEvent.click(screen.getByText("old name"));
      await userEvent.click(
        await screen.findByRole("button", { name: "Discard changes" }),
      );

      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue("1 + 1");
      expect(screen.queryByText("My column")).not.toBeInTheDocument();
    });

    it("should close the unchanged editor of a column that is renamed", async () => {
      const { getRecentExpressionNames } = setup({
        query: createOrdersQueryWithExpression("old name"),
      });

      await userEvent.click(screen.getByText("old name"));
      await screen.findByTestId("custom-expression-query-editor");
      await renameExpression("old name", "new name");

      expect(getRecentExpressionNames()).toEqual(["new name"]);
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
    });

    it("should close the unchanged editor of a column that uses the renamed column", async () => {
      setup({ query: createProductsQueryWithCompoundReferences() });

      await userEvent.click(screen.getByText("Bar"));
      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue("[Foo] * 2");
      await renameExpression("Foo", "Base price");

      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
      await userEvent.click(screen.getByText("Bar"));
      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toHaveValue("[Base price] * 2");
    });

    it("should not rename a column while another formula has unapplied changes, and keep that draft", async () => {
      const { onQueryChange } = setup({
        query: createOrdersQueryWithExpressions(["first", "second"]),
      });

      await userEvent.click(screen.getByText("second"));
      const editor = await screen.findByTestId(
        "custom-expression-query-editor",
      );
      await userEvent.type(editor, " + 2");
      await userEvent.dblClick(screen.getByText("first"));

      expect(
        screen.queryByRole("textbox", { name: "Rename first" }),
      ).not.toBeInTheDocument();
      expect(editor).toHaveValue("1 + 1 + 2");
      expect(onQueryChange).not.toHaveBeenCalled();
    });

    it("should name a new column while its formula has unapplied changes", async () => {
      const { getRecentExpressionNames } = setup();

      await userEvent.click(getAddButton());
      await userEvent.type(
        await screen.findByTestId("custom-expression-query-editor"),
        "1 + 1",
      );
      await renameExpression("Untitled", "My column");
      await userEvent.click(screen.getByRole("button", { name: "Run" }));
      await userEvent.click(
        await screen.findByRole("button", { name: "Done" }),
      );

      expect(getRecentExpressionNames()).toEqual(["My column"]);
    });

    it("should not rename a column while the prompt to discard changes is open", async () => {
      setup({ query: createOrdersQueryWithExpressions(["first", "second"]) });

      await userEvent.click(screen.getByText("second"));
      await userEvent.type(
        await screen.findByTestId("custom-expression-query-editor"),
        " + 1",
      );
      // the first click of a slow double-click asks to discard the changes
      await userEvent.click(screen.getByText("first"));
      await screen.findByRole("button", { name: "Discard changes" });
      fireEvent.doubleClick(screen.getByText("first"));

      expect(
        screen.queryByRole("textbox", { name: "Rename first" }),
      ).not.toBeInTheDocument();
    });

    it("should mark a column with unapplied formula changes, and not rename it", async () => {
      const { onQueryChange } = setup({
        query: createOrdersQueryWithExpression("old name"),
      });

      await userEvent.click(screen.getByText("old name"));
      const editor = await screen.findByTestId(
        "custom-expression-query-editor",
      );
      await userEvent.type(editor, " + 1");
      expect(
        within(getPill("old name")).getByRole("img", {
          name: "Unapplied changes",
        }),
      ).toBeInTheDocument();

      await userEvent.dblClick(screen.getByText("old name"));

      expect(
        screen.queryByRole("textbox", { name: "Rename old name" }),
      ).not.toBeInTheDocument();
      expect(onQueryChange).not.toHaveBeenCalled();
    });
  });

  describe("click timing", () => {
    beforeEach(() => {
      jest.useFakeTimers({ advanceTimers: true });
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    function setupUser() {
      return userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    }

    it("should open the formula of a clicked column only after the double-click delay", async () => {
      setup({ query: createOrdersQueryWithExpression("old name") });
      const user = setupUser();

      await user.click(screen.getByText("old name"));
      expect(getPill("old name")).not.toHaveAttribute("aria-current");

      act(() => jest.advanceTimersByTime(200));
      expect(getPill("old name")).toHaveAttribute("aria-current", "true");
      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toBeInTheDocument();
    });

    it("should not open the formula on a double-click", async () => {
      setup({ query: createOrdersQueryWithExpression("old name") });
      const user = setupUser();

      await user.dblClick(screen.getByText("old name"));
      act(() => jest.advanceTimersByTime(300));

      expect(getPill("old name")).not.toHaveAttribute("aria-current");
      expect(
        screen.getByRole("textbox", { name: "Rename old name" }),
      ).toHaveFocus();
    });

    it("should remove the source and its dependents on Remove when a click on another column is pending", async () => {
      const { onQueryChange, getRecentExpressionNames } = setup({
        query: createProductsQueryWithCompoundReferences(),
      });
      const user = setupUser();

      await user.click(screen.getByText("Quu"));
      act(() => jest.advanceTimersByTime(200));
      await user.type(
        await screen.findByTestId("custom-expression-query-editor"),
        " + 2",
      );
      await user.click(screen.getByText("Bar"));
      await user.click(screen.getByRole("button", { name: "Remove Foo" }));
      const removeButton = await screen.findByRole("button", {
        name: "Remove",
      });
      act(() => jest.advanceTimersByTime(200));
      expect(screen.getAllByRole("dialog")).toHaveLength(1);
      await user.click(removeButton);

      expect(onQueryChange).toHaveBeenCalledTimes(1);
      expect(getRecentExpressionNames()).toEqual([]);
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
    });

    it("should not open the formula when F2 follows a click", async () => {
      setup({ query: createOrdersQueryWithExpression("old name") });
      const user = setupUser();

      await user.click(screen.getByText("old name"));
      await user.keyboard("{F2}");
      act(() => jest.advanceTimersByTime(300));

      expect(getPill("old name")).not.toHaveAttribute("aria-current");
      expect(
        screen.getByRole("textbox", { name: "Rename old name" }),
      ).toHaveFocus();
    });
  });

  it("should open the formula of a focused column on Enter at once", async () => {
    setup({ query: createOrdersQueryWithExpression("old name") });

    getPill("old name").focus();
    await userEvent.keyboard("{Enter}");

    expect(getPill("old name")).toHaveAttribute("aria-current", "true");
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toBeInTheDocument();
  });

  it("should return the focus to a column when its formula editor closes", async () => {
    setup({ query: createOrdersQueryWithExpression("old name") });

    getPill("old name").focus();
    await userEvent.keyboard("{Enter}");
    const editor = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(editor).toHaveFocus());
    await userEvent.keyboard("{Escape}");

    await waitFor(() =>
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument(),
    );
    expect(getPill("old name")).toHaveFocus();
  });

  it("should describe only the keys that work on a pill", async () => {
    setup({ query: createOrdersQueryWithExpression("old name") });

    expect(getPill("old name")).toHaveAccessibleDescription(
      "Press Enter or Space to edit the formula, or F2 to rename the column",
    );
    await userEvent.click(getAddButton());
    expect(getPill("Untitled")).toHaveAccessibleDescription(
      "Press F2 to rename the column",
    );
  });

  it.each(["first", "second"])(
    "should move the focus to the new column after %s is removed while + is hidden",
    async (removedName) => {
      setup({ query: createOrdersQueryWithExpressions(["first", "second"]) });

      await userEvent.click(getAddButton());
      screen.getByRole("button", { name: `Remove ${removedName}` }).focus();
      await userEvent.keyboard("{Enter}");

      expect(screen.queryByText(removedName)).not.toBeInTheDocument();
      expect(getPill("Untitled")).toHaveFocus();
    },
  );

  describe("add button", () => {
    it("should hide the add button while a new column is drafted, and show it after Done", async () => {
      setup();

      await userEvent.click(getAddButton());
      expect(queryAddButton()).not.toBeInTheDocument();

      await userEvent.type(
        await screen.findByTestId("custom-expression-query-editor"),
        "1 + 1",
      );
      await userEvent.dblClick(screen.getByText("Untitled"));
      await userEvent.keyboard("Two{Enter}");
      await userEvent.click(screen.getByRole("button", { name: "Run" }));
      const doneButton = await screen.findByRole("button", { name: "Done" });
      expect(screen.getByRole("group", { name: "Two" })).toBeInTheDocument();
      expect(queryAddButton()).not.toBeInTheDocument();

      await userEvent.click(doneButton);
      expect(getAddButton()).toBeInTheDocument();
    });

    it.each(["Cancel", "Remove Untitled"])(
      "should show the add button with the focus when the new column is discarded with %s",
      async (buttonName) => {
        setup();

        await userEvent.click(getAddButton());
        await userEvent.click(screen.getByRole("button", { name: buttonName }));

        expect(getAddButton()).toHaveFocus();
      },
    );

    it("should hide the add button until a changed new column is discarded", async () => {
      setup();

      await userEvent.click(getAddButton());
      await userEvent.type(
        await screen.findByTestId("custom-expression-query-editor"),
        "1 + 1",
      );
      const removeDraftButton = screen.getByRole("button", {
        name: "Remove Untitled",
      });
      await userEvent.click(removeDraftButton);
      await userEvent.click(
        await screen.findByRole("button", { name: "Keep editing" }),
      );
      expect(queryAddButton()).not.toBeInTheDocument();

      await userEvent.click(removeDraftButton);
      await userEvent.click(
        await screen.findByRole("button", { name: "Discard changes" }),
      );
      expect(
        await screen.findByRole("button", { name: "Add a custom column" }),
      ).toBeInTheDocument();
    });

    it("should keep the add button while an existing column is edited", async () => {
      setup({ query: createOrdersQueryWithExpression("old name") });

      await userEvent.click(screen.getByText("old name"));

      expect(
        await screen.findByTestId("custom-expression-query-editor"),
      ).toBeInTheDocument();
      expect(getAddButton()).toBeInTheDocument();
    });
  });

  it("should not edit, rename or remove a column when read-only", async () => {
    setup({
      query: createOrdersQueryWithExpression("old name"),
      readOnly: true,
    });

    await userEvent.dblClick(screen.getByText("old name"));

    expect(screen.queryByRole("textbox")).not.toBeInTheDocument();
    expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(screen.queryByRole("group")).not.toBeInTheDocument();
  });
});
