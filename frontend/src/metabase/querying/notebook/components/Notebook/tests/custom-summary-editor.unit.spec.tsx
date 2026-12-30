import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { act, fireEvent, screen, waitFor, within } from "__support__/ui";
import type { AiFormulaResult } from "metabase/querying/components/expressions/AiFormulaGenerator";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";

import {
  CLOSE_MODAL_TITLE,
  askAi,
  createQuery,
  getClauseNames,
  getSummarizeStep,
  openClause,
  openNewClause,
  queryEditor,
  run,
  setup,
  typeFormula,
} from "./custom-filter-and-summary-setup";

registerVisualizations();

describe("Notebook > custom summary editor", () => {
  afterEach(() => jest.useRealTimers());

  it("should close an unchanged custom summary on Done, or when its open pill is clicked again", async () => {
    const { onUpdateQuestion } = setup();

    await openClause(getSummarizeStep(), "Average order");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());

    await openClause(getSummarizeStep(), "Average order");
    await userEvent.click(
      within(getSummarizeStep()).getByText("Average order"),
    );
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should apply only the edited summary once, close its preview, and keep its custom name and the groupings", async () => {
    const { query, onUpdateQuestion, getUpdatedQuery } = setup();
    await userEvent.click(
      within(getSummarizeStep()).getByTestId("step-preview-button"),
    );

    const input = await openClause(getSummarizeStep(), "Average order");
    expect(input).toHaveValue("Sum([Total]) / Count()");

    await typeFormula(input, "Sum([Subtotal]) / Count()");
    await userEvent.click(await run());

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    const updatedQuery = getUpdatedQuery();
    expect(getClauseNames(updatedQuery)).toEqual(getClauseNames(query));
    const [, averageOrder] = Lib.aggregations(updatedQuery, 0);
    expect(Lib.displayInfo(updatedQuery, 0, averageOrder).isNamed).toBe(true);

    const reopenedInput = await openClause(getSummarizeStep(), "Average order");
    expect(reopenedInput).toHaveValue("Sum([Subtotal]) / Count()");
  });

  it("should ask before the New summary pill closes a draft with a formula, and keep the draft on Keep editing", async () => {
    setup();
    const input = await openNewClause(getSummarizeStep());
    await typeFormula(input, "Count()");

    await userEvent.click(within(getSummarizeStep()).getByText("New summary"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    expect(input).toHaveValue("Count()");
  });

  it("should keep a step removal that the dialog asks about while a New summary click waits for a double-click", async () => {
    const { getUpdatedQuery } = setup();
    await typeFormula(await openNewClause(getSummarizeStep()), "Count()");

    jest.useFakeTimers();
    fireEvent.click(within(getSummarizeStep()).getByText("New summary"), {
      detail: 1,
    });
    fireEvent.click(
      within(getSummarizeStep()).getByRole("img", { name: "Remove step" }),
    );
    act(() => jest.advanceTimersByTime(300));
    jest.useRealTimers();
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() =>
      expect(Lib.aggregations(getUpdatedQuery(), 0)).toEqual([]),
    );
  });

  it("should keep a new summary open when a click on its pill ends a rename", async () => {
    setup();
    await openNewClause(getSummarizeStep());
    const pill = within(getSummarizeStep()).getByRole("group", {
      name: "New summary",
    });
    act(() => pill.focus());
    await userEvent.keyboard("{F2}");
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename New summary" }),
      "Orders",
    );

    // a press on the pill around the name field moves the focus to the pill
    jest.useFakeTimers();
    fireEvent.mouseDown(pill);
    act(() => pill.focus());
    fireEvent.click(pill, { detail: 1 });
    act(() => jest.advanceTimersByTime(300));

    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(queryEditor()).toBeInTheDocument();
    expect(pill).toHaveAccessibleName("Orders");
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

  it("should keep the changed formula of a standard summary when its pill is clicked again, and apply it once on Done", async () => {
    const { query, onUpdateQuestion, getUpdatedQuery } = setup();
    const pill = within(getSummarizeStep()).getByText("Count");
    await userEvent.click(pill);
    await userEvent.click(await screen.findByText("Custom Expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(input).toHaveValue("Count()"));
    await typeFormula(input, "Count() * 2");

    await userEvent.click(pill);

    expect(screen.queryByTestId("clause-popover")).not.toBeInTheDocument();
    expect(screen.getByTestId("custom-expression-query-editor")).toBe(input);
    expect(input).toHaveValue("Count() * 2");
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(await run());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    const originalNames = getClauseNames(query);
    const { aggregations } = getClauseNames(getUpdatedQuery());
    expect(aggregations[0]).not.toBe("Count");
    expect(aggregations.slice(1)).toEqual(originalNames.aggregations.slice(1));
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

  it("should keep a summary rename when removing another summary", async () => {
    const { getUpdatedQuery } = setup();
    await startRename("Average order", "Renamed");
    await userEvent.click(
      screen.getByRole("button", { name: "Remove Total sum" }),
    );

    await waitFor(() =>
      expect(getClauseNames(getUpdatedQuery()).aggregations).toEqual([
        "Count",
        "Renamed",
        "Max of Total × 2",
      ]),
    );
  });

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
    await userEvent.keyboard("{Control>}{Enter}{/Control}");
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

  it("should not rename a summary on F2 on its remove button", async () => {
    setup();

    const removeButton = within(getSummarizeStep()).getByRole("button", {
      name: "Remove Average order",
    });
    act(() => removeButton.focus());
    await userEvent.keyboard("{F2}");

    expect(
      screen.queryByLabelText("Rename Average order"),
    ).not.toBeInTheDocument();
  });
});

describe("Notebook > add button of the summarize step", () => {
  it("should hide the add button while a new summary is a draft, keep the grouping button, and show the add button again after Cancel", async () => {
    setup();
    const aggregations = within(screen.getByTestId("aggregate-step"));
    const breakouts = within(screen.getByTestId("breakout-step"));

    await userEvent.click(aggregations.getByLabelText("add icon"));
    await userEvent.click(await screen.findByText("Custom Expression"));
    expect(aggregations.getByText("New summary")).toBeInTheDocument();
    expect(aggregations.queryByLabelText("add icon")).not.toBeInTheDocument();
    expect(breakouts.getByLabelText("add icon")).toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("button", { name: "Cancel" }),
    );
    expect(aggregations.getByLabelText("add icon")).toBeInTheDocument();
  });
});

describe("Notebook > new custom summary after the last grouping is removed", () => {
  it("should remove the grouping at once and keep the step and the draft", async () => {
    const { changeHostQuery, getUpdatedQuery } = setup();
    changeHostQuery((query) =>
      Lib.aggregations(query, 0).reduce(
        (query, aggregation) => Lib.removeClause(query, 0, aggregation),
        query,
      ),
    );
    await userEvent.click(screen.getByText("Pick a function or metric"));
    await userEvent.click(await screen.findByText("Custom Expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await typeFormula(input, "Sum([Total]) / Count()");

    const groupingPill = screen
      .getAllByTestId("notebook-cell-item")
      .find((item) => item.textContent === "Created At: Month");
    await userEvent.click(
      within(checkNotNull(groupingPill)).getByLabelText("close icon"),
    );

    await waitFor(() =>
      expect(Lib.breakouts(getUpdatedQuery(), 0)).toHaveLength(0),
    );
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(screen.getByTestId("custom-expression-query-editor")).toBe(input);
    expect(input).toHaveValue("Sum([Total]) / Count()");

    await userEvent.click(await run());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(Lib.aggregations(getUpdatedQuery(), 0)).toHaveLength(1);
  });
});

describe("Notebook > custom summary pills from the keyboard", () => {
  it("should open a custom summary on Space, and mark the open pill", async () => {
    setup();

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
});

describe("Notebook > custom summary editor > Ask AI", () => {
  function getLastPreviewRequestBody() {
    const call = fetchMock.callHistory.lastCall("path:/api/dataset", {
      method: "POST",
    });
    return String(call?.options.body);
  }

  async function answerAverageTotal(
    answerAi: (result: AiFormulaResult) => Promise<void>,
    name: string,
  ) {
    await askAi("average order total");
    await answerAi({
      status: "generated",
      expression: "Sum([Total]) / Count()",
      name,
    });
  }

  async function applyNewSummary() {
    await userEvent.click(await screen.findByRole("button", { name: "Done" }));
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
  }

  it("should ask AI for a summary, and add it with its suggested name and the groupings on Done", async () => {
    const { query, aiRequests, answerAi, getUpdatedQuery } = setup({
      hasAi: true,
    });
    await userEvent.click(
      within(getSummarizeStep()).getByTestId("step-preview-button"),
    );

    await openNewClause(getSummarizeStep());
    await answerAverageTotal(answerAi, "Average total");
    expect(aiRequests).toEqual([
      expect.objectContaining({
        mode: "aggregation",
        prompt: "average order total",
      }),
    ]);
    await waitFor(() =>
      expect(getLastPreviewRequestBody()).toContain('"Average total"'),
    );
    await applyNewSummary();

    const originalNames = getClauseNames(query);
    const updatedNames = getClauseNames(getUpdatedQuery());
    expect(updatedNames.aggregations).toEqual([
      ...originalNames.aggregations,
      "Average total",
    ]);
    expect(updatedNames.breakouts).toEqual(originalNames.breakouts);
  });

  it("should keep the name that the user gives a new summary over the name that AI suggests", async () => {
    const { query, answerAi, getUpdatedQuery } = setup({ hasAi: true });

    await openNewClause(getSummarizeStep());
    await userEvent.dblClick(
      within(getSummarizeStep()).getByText("New summary"),
    );
    await userEvent.type(
      screen.getByRole("textbox", { name: "Rename New summary" }),
      "Order average{Enter}",
    );
    await answerAverageTotal(answerAi, "Average total");
    await applyNewSummary();

    expect(getClauseNames(getUpdatedQuery()).aggregations).toEqual([
      ...getClauseNames(query).aggregations,
      "Order average",
    ]);
  });

  it("should name a new summary after its formula when AI suggests a blank name", async () => {
    const { answerAi, getUpdatedQuery } = setup({ hasAi: true });

    await openNewClause(getSummarizeStep());
    await answerAverageTotal(answerAi, "  ");
    await applyNewSummary();

    const updatedQuery = getUpdatedQuery();
    const newSummary = checkNotNull(Lib.aggregations(updatedQuery, 0).at(-1));
    expect(Lib.displayInfo(updatedQuery, 0, newSummary).isNamed).toBeFalsy();
  });
});
