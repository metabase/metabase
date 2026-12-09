import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { setupDatabaseEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { createMockNotebookStep } from "../../test-utils";
import { NotebookEditorProvider } from "../NotebookEditorProvider";

import { ExpressionStep } from "./ExpressionStep";

type SetupOpts = {
  query?: Lib.Query;
  isLastOpened?: boolean;
};

function setup({
  query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  isLastOpened = false,
}: SetupOpts = {}) {
  const onQueryChange = jest.fn<void, [Lib.Query]>();
  setupDatabaseEndpoints(createSampleDatabase());

  // feeds each updated query back into the step, as the notebook does
  function ExpressionStepWithQueryUpdates() {
    const [currentQuery, setCurrentQuery] = useState(query);
    const step = createMockNotebookStep({
      type: "expression",
      query: currentQuery,
    });

    const handleUpdateQuery = async (nextQuery: Lib.Query) => {
      setCurrentQuery(nextQuery);
      onQueryChange(nextQuery);
    };

    return (
      <ExpressionStep
        step={step}
        color="text-disabled"
        stageIndex={step.stageIndex}
        query={step.query}
        updateQuery={handleUpdateQuery}
        isLastOpened={isLastOpened}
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

async function addExpression(formula: string) {
  await userEvent.click(screen.getByRole("img", { name: "add icon" }));
  await runAndApply(formula);
}

function createOrdersQueryWithExpression(name: string) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        expressions: [
          {
            name,
            value: {
              type: "operator",
              operator: "+",
              args: [
                { type: "literal", value: 1 },
                { type: "literal", value: 1 },
              ],
            },
          },
        ],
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

    const expressionItem = screen.getByText("expression name");
    await userEvent.click(
      within(expressionItem).getByRole("img", { name: "close icon" }),
    );

    expect(Lib.expressions(getRecentQuery(), 0)).toHaveLength(0);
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
});
