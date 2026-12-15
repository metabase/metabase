import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  setupAdhocQueryEndpoint,
  setupDatabasesEndpoints,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_METADATA, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { Notebook } from "../Notebook";

registerVisualizations();

const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";

function createQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "QUANTITY" },
              { type: "literal", value: 2 },
            ],
          },
          {
            type: "operator",
            operator: ">",
            args: [
              {
                type: "operator",
                operator: "+",
                args: [
                  { type: "column", name: "SUBTOTAL" },
                  { type: "column", name: "TAX" },
                ],
              },
              { type: "literal", value: 100 },
            ],
          },
        ],
        aggregations: [
          { type: "operator", operator: "count" },
          {
            name: "Average order",
            value: {
              type: "operator",
              operator: "/",
              args: [
                {
                  type: "operator",
                  operator: "sum",
                  args: [{ type: "column", name: "TOTAL" }],
                },
                { type: "operator", operator: "count" },
              ],
            },
          },
          {
            type: "operator",
            operator: "*",
            args: [
              {
                type: "operator",
                operator: "max",
                args: [{ type: "column", name: "TOTAL" }],
              },
              { type: "literal", value: 2 },
            ],
          },
          {
            name: "Total sum",
            value: {
              type: "operator",
              operator: "sum",
              args: [{ type: "column", name: "TOTAL" }],
            },
          },
        ],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
      {
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              { type: "column", name: "count" },
              { type: "literal", value: 5 },
            ],
          },
        ],
      },
    ],
  });
}

function getClauseNames(query: Lib.Query) {
  const getNames = (clauses: Lib.Clause[], stageIndex: number) =>
    clauses.map(
      (clause) => Lib.displayInfo(query, stageIndex, clause).displayName,
    );
  return {
    filters: getNames(Lib.filters(query, 0), 0),
    aggregations: getNames(Lib.aggregations(query, 0), 0),
    breakouts: getNames(Lib.breakouts(query, 0), 0),
    nextStageFilters: getNames(Lib.filters(query, 1), 1),
  };
}

function setup() {
  const query = createQuery();
  const onUpdateQuestion = jest.fn<void, [Question]>();
  let setHostQuestion: (
    update: (question: Question) => Question,
  ) => void = () => undefined;
  setupDatabasesEndpoints([createSampleDatabase()]);
  setupAdhocQueryEndpoint(() => createMockDataset());
  mockGetBoundingClientRect();

  function StatefulNotebook() {
    const [question, setQuestion] = useState(() =>
      new Question(createMockCard(), SAMPLE_METADATA).setQuery(query),
    );
    setHostQuestion = setQuestion;
    return (
      <Notebook
        question={question}
        reportTimezone="UTC"
        isDirty={false}
        isRunnable={false}
        isResultDirty={false}
        hasVisualizeButton={false}
        runQuestionQuery={async () => undefined}
        updateQuestion={async (question) => {
          onUpdateQuestion(question);
          setQuestion(question);
        }}
      />
    );
  }

  renderWithProviders(<StatefulNotebook />);

  function getUpdatedQuery() {
    const [question] = checkNotNull(onUpdateQuestion.mock.lastCall);
    return question.query();
  }

  /** Changes the query from outside the notebook, as another view of the question can. */
  function changeHostQuery(change: (query: Lib.Query) => Lib.Query) {
    act(() =>
      setHostQuestion((question) =>
        question.setQuery(change(question.query())),
      ),
    );
  }

  return { query, onUpdateQuestion, getUpdatedQuery, changeHostQuery };
}

function getFilterStep() {
  return screen.getByTestId("step-filter-0-0");
}

function getSummarizeStep() {
  return screen.getByTestId("step-summarize-0-0");
}

function queryEditor() {
  return screen.queryByTestId("expression-editor");
}

async function openClause(step: HTMLElement, name: string) {
  await userEvent.click(within(step).getByText(name));
  const input = await screen.findByTestId("custom-expression-query-editor");
  await waitFor(() => expect(input).not.toHaveValue(""));
  return input;
}

async function typeFormula(input: HTMLElement, formula: string) {
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
}

async function run() {
  await userEvent.click(screen.getByRole("button", { name: "Run" }));
  return screen.findByRole("button", { name: "Done" });
}

describe("Notebook > custom filter editor", () => {
  it("should open a custom filter in the inline editor with its formula", async () => {
    setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );

    expect(input).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(screen.getByRole("button", { name: "Run" })).toBeInTheDocument();
    expect(screen.queryByTestId("clause-popover")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Open list of expressions" }),
    ).not.toBeInTheDocument();
  });

  it("should mark a standard filter that Custom Expression opens in the inline editor", async () => {
    setup();

    await userEvent.click(
      within(getFilterStep()).getByText("Quantity is greater than 2"),
    );
    await userEvent.click(await screen.findByLabelText("Back"));
    await userEvent.click(await screen.findByText(/Custom expression/i));

    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toBeInTheDocument();
    const quantityPill = within(getFilterStep())
      .getAllByTestId("notebook-cell-item")
      .find((item) => item.textContent === "Quantity is greater than 2");
    expect(quantityPill).toHaveAttribute("aria-current", "true");
  });

  it("should keep the popover for a standard filter", async () => {
    setup();

    await userEvent.click(
      within(getFilterStep()).getByText("Quantity is greater than 2"),
    );

    expect(await screen.findByTestId("clause-popover")).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should preview on Run, and apply only the edited filter once on Done", async () => {
    const { query, onUpdateQuestion, getUpdatedQuery } = setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax] > 200");
    const doneButton = await run();

    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(doneButton);

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    const originalNames = getClauseNames(query);
    expect(getClauseNames(getUpdatedQuery())).toEqual({
      ...originalNames,
      filters: [originalNames.filters[0], "Subtotal + Tax is greater than 200"],
    });
  });

  it("should show the applied formula when the filter is opened again", async () => {
    setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax] > 200");
    await userEvent.click(await run());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());

    const reopenedInput = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 200",
    );
    expect(reopenedInput).toHaveValue("[Subtotal] + [Tax] > 200");
  });

  it("should run the formula on Mod+Enter", async () => {
    setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax] > 200");
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    expect(
      await screen.findByRole("button", { name: "Done" }),
    ).toBeInTheDocument();
  });

  it("should show an error for a formula that isn't a filter, and keep the question", async () => {
    const { onUpdateQuestion } = setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax]");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(input).toHaveValue("[Subtotal] + [Tax]");
    expect(
      screen.queryByRole("button", { name: "Done" }),
    ).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should clear the error when the same formula runs after the query gains its column", async () => {
    const { changeHostQuery } = setup();
    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Doubled] > 1");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));
    expect(await screen.findByRole("alert")).toBeInTheDocument();

    changeHostQuery((query) =>
      Lib.expression(query, 0, "Doubled", Lib.expressionClause("+", [1, 1])),
    );
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    expect(
      await screen.findByRole("button", { name: "Done" }),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should ask before Escape discards a changed formula, and keep the question", async () => {
    const { onUpdateQuestion } = setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax] > 200");
    await userEvent.keyboard("{Escape}");

    expect(await screen.findByText(CLOSE_MODAL_TITLE)).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Discard changes" }),
    );

    expect(queryEditor()).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should close an emptied filter on Cancel and keep its formula", async () => {
    const { onUpdateQuestion } = setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await userEvent.clear(input);
    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(queryEditor()).not.toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
    expect(
      within(getFilterStep()).getByText("Subtotal + Tax is greater than 100"),
    ).toBeInTheDocument();
  });

  it("should keep a changed formula when its open pill is clicked after another step changes", async () => {
    const { changeHostQuery } = setup();
    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax] > 200");

    changeHostQuery((query) => {
      const [, , , totalSum] = Lib.aggregations(query, 0);
      return Lib.removeClause(query, 0, totalSum);
    });
    await userEvent.click(
      within(getFilterStep()).getByText("Subtotal + Tax is greater than 100"),
    );

    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(screen.getByTestId("custom-expression-query-editor")).toHaveValue(
      "[Subtotal] + [Tax] > 200",
    );
  });

  it("should ask before removing a filter whose formula has changes", async () => {
    const { onUpdateQuestion, getUpdatedQuery } = setup();
    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );
    await typeFormula(input, "[Subtotal] + [Tax] > 200");

    await userEvent.click(
      screen.getByRole("button", {
        name: "Remove Subtotal + Tax is greater than 100",
      }),
    );
    expect(await screen.findByText(CLOSE_MODAL_TITLE)).toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(
      screen.getByRole("button", { name: "Discard changes" }),
    );
    expect(getClauseNames(getUpdatedQuery()).filters).toEqual([
      "Quantity is greater than 2",
    ]);
  });

  it("should close the editor when its filter is removed", async () => {
    const { getUpdatedQuery } = setup();

    await openClause(getFilterStep(), "Subtotal + Tax is greater than 100");
    await userEvent.click(
      screen.getByRole("button", {
        name: "Remove Subtotal + Tax is greater than 100",
      }),
    );

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(getClauseNames(getUpdatedQuery()).filters).toEqual([
      "Quantity is greater than 2",
    ]);
  });
});

describe("Notebook > custom summary editor", () => {
  it("should apply only the edited summary once, and keep its custom name and the groupings", async () => {
    const { query, onUpdateQuestion, getUpdatedQuery } = setup();

    const input = await openClause(getSummarizeStep(), "Average order");
    expect(input).toHaveValue("Sum([Total]) / Count()");

    await typeFormula(input, "Sum([Subtotal]) / Count()");
    await userEvent.click(await run());

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    const updatedQuery = getUpdatedQuery();
    expect(getClauseNames(updatedQuery)).toEqual(getClauseNames(query));
    const [, averageOrder] = Lib.aggregations(updatedQuery, 0);
    expect(Lib.displayInfo(updatedQuery, 0, averageOrder).isNamed).toBe(true);

    const reopenedInput = await openClause(getSummarizeStep(), "Average order");
    expect(reopenedInput).toHaveValue("Sum([Subtotal]) / Count()");
  });

  it("should not name a summary that had no custom name", async () => {
    const { getUpdatedQuery } = setup();
    const [, , unnamedSummary] = Lib.aggregations(createQuery(), 0);
    const name = Lib.displayInfo(createQuery(), 0, unnamedSummary).displayName;

    const input = await openClause(getSummarizeStep(), name);
    await typeFormula(input, "Max([Total]) * 3");
    await userEvent.click(await run());

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    const updatedQuery = getUpdatedQuery();
    const [, , editedSummary] = Lib.aggregations(updatedQuery, 0);
    expect(Lib.displayInfo(updatedQuery, 0, editedSummary).isNamed).toBeFalsy();
  });

  it("should keep the popover for a standard summary", async () => {
    setup();

    await userEvent.click(within(getSummarizeStep()).getByText("Count"));

    expect(await screen.findByTestId("clause-popover")).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should show an error for a formula that isn't a summary, and keep the question", async () => {
    const { onUpdateQuestion } = setup();

    const input = await openClause(getSummarizeStep(), "Average order");
    await typeFormula(input, "[Total] + 1");
    await userEvent.click(screen.getByRole("button", { name: "Run" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });
});

describe("Notebook > new custom filter and summary", () => {
  it("should add a custom filter from the step once on Done, and drop a removed draft", async () => {
    const { query, onUpdateQuestion, getUpdatedQuery } = setup();

    await userEvent.click(within(getFilterStep()).getByLabelText("add icon"));
    await userEvent.click(await screen.findByText("Custom Expression"));
    await userEvent.click(
      screen.getByRole("button", { name: "Remove New filter" }),
    );
    expect(queryEditor()).not.toBeInTheDocument();

    await userEvent.click(within(getFilterStep()).getByLabelText("add icon"));
    await userEvent.click(await screen.findByText("Custom Expression"));
    expect(within(getFilterStep()).getByText("New filter")).toBeInTheDocument();
    const input = await screen.findByTestId("custom-expression-query-editor");
    await typeFormula(input, "[Discount] > 0");
    await userEvent.click(await run());

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    const originalNames = getClauseNames(query);
    expect(getClauseNames(getUpdatedQuery())).toEqual({
      ...originalNames,
      filters: [...originalNames.filters, "Discount is greater than 0"],
    });
  });
});

describe("Notebook > rename a summary", () => {
  async function startRename(name: string, nextName: string) {
    act(() => within(getSummarizeStep()).getByRole("group", { name }).focus());
    await userEvent.keyboard("{F2}");
    const nameInput = await screen.findByLabelText(`Rename ${name}`);
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, nextName);
    return nameInput;
  }

  it.each([
    {
      change: "moves",
      changeQuery: (query: Lib.Query) => {
        const [, averageOrder, maxTotal] = Lib.aggregations(query, 0);
        return Lib.swapClauses(query, 0, averageOrder, maxTotal);
      },
    },
    {
      change: "is removed",
      changeQuery: (query: Lib.Query) => {
        const [, averageOrder] = Lib.aggregations(query, 0);
        return Lib.removeClause(query, 0, averageOrder);
      },
    },
  ])(
    "should end a rename without a change when the summary $change",
    async ({ changeQuery }) => {
      const { onUpdateQuestion, changeHostQuery } = setup();
      await startRename("Average order", "Renamed");

      changeHostQuery(changeQuery);
      await userEvent.keyboard("{Enter}");

      expect(
        screen.queryByLabelText("Rename Average order"),
      ).not.toBeInTheDocument();
      expect(onUpdateQuestion).not.toHaveBeenCalled();
    },
  );

  it("should keep the typed name when another clause changes", async () => {
    const { getUpdatedQuery, changeHostQuery } = setup();
    const nameInput = await startRename("Average order", "Renamed");

    changeHostQuery((query) => {
      const [quantityFilter] = Lib.filters(query, 0);
      return Lib.removeClause(query, 0, quantityFilter);
    });
    expect(nameInput).toHaveValue("Renamed");
    await userEvent.type(nameInput, "{Enter}");

    const { filters, aggregations } = getClauseNames(getUpdatedQuery());
    expect(filters).toEqual(["Subtotal + Tax is greater than 100"]);
    expect(aggregations).toEqual([
      "Count",
      "Renamed",
      "Max of Total × 2",
      "Total sum",
    ]);
  });

  it("should rename a custom summary on double-click, and keep the name after a formula edit", async () => {
    const { query, getUpdatedQuery } = setup();

    await userEvent.dblClick(
      within(getSummarizeStep()).getByText("Average order"),
    );
    const nameInput = await screen.findByLabelText("Rename Average order");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Order average{Enter}");

    const originalNames = getClauseNames(query);
    expect(getClauseNames(getUpdatedQuery())).toEqual({
      ...originalNames,
      aggregations: [
        "Count",
        "Order average",
        ...originalNames.aggregations.slice(2),
      ],
    });

    const input = await openClause(getSummarizeStep(), "Order average");
    await typeFormula(input, "Sum([Subtotal]) / Count()");
    await userEvent.click(await run());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(getClauseNames(getUpdatedQuery()).aggregations[1]).toBe(
      "Order average",
    );
  });

  async function pressF2(name: string) {
    act(() => within(getSummarizeStep()).getByRole("group", { name }).focus());
    await userEvent.keyboard("{F2}");
  }

  it("should refuse a rename while the open formula has changes", async () => {
    setup();
    const input = await openClause(getSummarizeStep(), "Average order");
    await typeFormula(input, "Sum([Subtotal]) / Count()");

    await pressF2("Total sum");

    expect(screen.queryByLabelText("Rename Total sum")).not.toBeInTheDocument();
    expect(input).toHaveValue("Sum([Subtotal]) / Count()");
  });

  it("should close an unchanged editor on a rename, and keep the preview of its Run", async () => {
    setup();
    await openClause(getSummarizeStep(), "Average order");
    await run();
    expect(await screen.findByTestId("preview-root")).toBeInTheDocument();

    await pressF2("Total sum");

    expect(
      await screen.findByLabelText("Rename Total sum"),
    ).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
    expect(screen.getByTestId("preview-root")).toBeInTheDocument();
  });

  it("should rename a named standard summary on F2", async () => {
    const { query, getUpdatedQuery } = setup();

    const pill = within(getSummarizeStep()).getByRole("group", {
      name: "Total sum",
    });
    act(() => pill.focus());
    await userEvent.keyboard("{F2}");
    const nameInput = await screen.findByLabelText("Rename Total sum");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Revenue{Enter}");

    const originalNames = getClauseNames(query);
    expect(getClauseNames(getUpdatedQuery())).toEqual({
      ...originalNames,
      aggregations: [...originalNames.aggregations.slice(0, 3), "Revenue"],
    });
  });
});

describe("Notebook > custom filter and summary pills from the keyboard", () => {
  it("should open a custom filter on Enter and a custom summary on Space, and mark the open pill", async () => {
    setup();

    const filterPill = within(getFilterStep()).getByRole("group", {
      name: "Subtotal + Tax is greater than 100",
    });
    expect(filterPill).toHaveAccessibleDescription(
      "Press Enter or Space to edit the formula",
    );
    act(() => filterPill.focus());
    await userEvent.keyboard("{Enter}");
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(filterPill).toHaveAttribute("aria-current", "true");
    await userEvent.keyboard("{Escape}");
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(filterPill).toHaveFocus();

    const summaryPill = within(getSummarizeStep()).getByRole("group", {
      name: "Average order",
    });
    expect(summaryPill).toHaveAccessibleDescription(
      "Press Enter or Space to edit the formula, or F2 to rename it",
    );
    act(() => summaryPill.focus());
    await userEvent.keyboard(" ");
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue("Sum([Total]) / Count()");
    expect(summaryPill).toHaveAttribute("aria-current", "true");
  });

  it("should remove a custom filter with its own button", async () => {
    const { getUpdatedQuery } = setup();

    const removeButton = within(getFilterStep()).getByRole("button", {
      name: "Remove Subtotal + Tax is greater than 100",
    });
    act(() => removeButton.focus());
    await userEvent.keyboard("{Enter}");

    expect(getClauseNames(getUpdatedQuery()).filters).toEqual([
      "Quantity is greater than 2",
    ]);
    expect(queryEditor()).not.toBeInTheDocument();
  });
});
