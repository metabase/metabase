import userEvent from "@testing-library/user-event";

import { act, screen, waitFor, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";

import {
  CLOSE_MODAL_TITLE,
  askAi,
  getClauseNames,
  getFilterStep,
  openClause,
  openNewClause,
  queryEditor,
  run,
  setup,
  typeFormula,
} from "./custom-filter-and-summary-setup";

registerVisualizations();

describe("Notebook > custom filter editor", () => {
  it("should open a custom filter in the inline editor with its formula", async () => {
    setup();

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );

    expect(input).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();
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

  it("should keep the changed formula of a standard filter when its pill is clicked again, and apply it once on Done", async () => {
    const { query, onUpdateQuestion, getUpdatedQuery } = setup();
    const pill = within(getFilterStep()).getByText(
      "Quantity is greater than 2",
    );
    await userEvent.click(pill);
    await userEvent.click(await screen.findByLabelText("Back"));
    await userEvent.click(await screen.findByText(/Custom expression/i));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await typeFormula(input, "[Quantity] > 5");

    await userEvent.click(pill);

    expect(screen.queryByTestId("clause-popover")).not.toBeInTheDocument();
    expect(screen.getByTestId("custom-expression-query-editor")).toBe(input);
    expect(input).toHaveValue("[Quantity] > 5");
    expect(onUpdateQuestion).not.toHaveBeenCalled();

    await userEvent.click(await run());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).toHaveBeenCalledTimes(1);
    const originalNames = getClauseNames(query);
    expect(getClauseNames(getUpdatedQuery())).toEqual({
      ...originalNames,
      filters: ["Quantity is greater than 5", originalNames.filters[1]],
    });
  });

  it("should keep the popover for a standard filter", async () => {
    setup();

    await userEvent.click(
      within(getFilterStep()).getByText("Quantity is greater than 2"),
    );

    expect(await screen.findByTestId("clause-popover")).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
  });

  it("should preview on Run, and apply only the edited filter once on Done, which closes the preview", async () => {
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
    expect(screen.queryByTestId("preview-root")).not.toBeInTheDocument();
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
    // the preview can show an alert of its own
    expect(
      within(checkNotNull(queryEditor())).queryByRole("alert"),
    ).not.toBeInTheDocument();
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

  it("should close an unchanged custom filter when its open pill is clicked again", async () => {
    const { onUpdateQuestion } = setup();
    await openClause(getFilterStep(), "Subtotal + Tax is greater than 100");

    await userEvent.click(
      within(getFilterStep()).getByText("Subtotal + Tax is greater than 100"),
    );

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should close a changed formula after a discard when its open pill is clicked after another step changes", async () => {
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
    expect(screen.getByTestId("custom-expression-query-editor")).toHaveValue(
      "[Subtotal] + [Tax] > 200",
    );
    await userEvent.click(
      within(getFilterStep()).getByText("Subtotal + Tax is greater than 100"),
    );

    await userEvent.click(
      within(
        await screen.findByRole("dialog", { name: CLOSE_MODAL_TITLE }),
      ).getByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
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

describe("Notebook > new custom filter", () => {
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

  it("should close an empty new filter from its pill at once, and ask first when it has a formula", async () => {
    const { onUpdateQuestion } = setup();
    const clickDraftPill = () =>
      userEvent.click(within(getFilterStep()).getByText("New filter"));

    await openNewClause(getFilterStep());
    expect(
      within(getFilterStep()).queryByRole("group", { name: "New filter" }),
    ).not.toBeInTheDocument();
    await clickDraftPill();
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();

    await typeFormula(await openNewClause(getFilterStep()), "[Discount] > 0");
    await clickDraftPill();
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });
});

describe("Notebook > add button of the filter step", () => {
  it("should hide the add button while a new filter is a draft, and show it again after Cancel", async () => {
    setup();
    const filterStep = within(getFilterStep());

    await userEvent.click(filterStep.getByLabelText("add icon"));
    await userEvent.click(await screen.findByText("Custom Expression"));
    expect(filterStep.getByText("New filter")).toBeInTheDocument();
    expect(filterStep.queryByLabelText("add icon")).not.toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("button", { name: "Cancel" }),
    );
    expect(filterStep.getByLabelText("add icon")).toBeInTheDocument();
  });

  it("should hide the prompt of an empty step while its first filter is a draft, and show it with a closed picker after Cancel", async () => {
    const { changeHostQuery } = setup();
    changeHostQuery((query) =>
      Lib.filters(query, 0).reduce(
        (query, filter) => Lib.removeClause(query, 0, filter),
        query,
      ),
    );
    const prompt = "Add filters to narrow your answer";

    await userEvent.click(screen.getByRole("button", { name: "Filter" }));
    await userEvent.click(await screen.findByText("Custom Expression"));
    expect(within(getFilterStep()).getByText("New filter")).toBeInTheDocument();
    expect(screen.queryByText(prompt)).not.toBeInTheDocument();
    expect(
      within(getFilterStep()).queryByLabelText("add icon"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("button", { name: "Cancel" }),
    );
    expect(screen.getByText(prompt)).toBeInTheDocument();
    expect(screen.queryByTestId("clause-popover")).not.toBeInTheDocument();
  });
});

describe("Notebook > new custom filter after the last saved filter is removed", () => {
  async function openDraftAndRemoveSavedFilter() {
    const utils = setup();
    utils.changeHostQuery((query) => {
      const [, customFilter] = Lib.filters(query, 0);
      return Lib.removeClause(query, 0, customFilter);
    });
    await userEvent.click(within(getFilterStep()).getByLabelText("add icon"));
    await userEvent.click(await screen.findByText("Custom Expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await typeFormula(input, "[Discount] > 0");

    const savedPill = within(getFilterStep())
      .getAllByTestId("notebook-cell-item")
      .find((item) => item.textContent === "Quantity is greater than 2");
    await userEvent.click(
      within(checkNotNull(savedPill)).getByLabelText("close icon"),
    );
    return { ...utils, input };
  }

  it("should remove the saved filter at once and keep the step and the draft", async () => {
    const { input, getUpdatedQuery } = await openDraftAndRemoveSavedFilter();

    await waitFor(() =>
      expect(getClauseNames(getUpdatedQuery()).filters).toEqual([]),
    );
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(within(getFilterStep()).getByText("New filter")).toBeInTheDocument();
    expect(screen.getByTestId("custom-expression-query-editor")).toBe(input);
    expect(input).toHaveValue("[Discount] > 0");

    await userEvent.click(await run());
    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(getClauseNames(getUpdatedQuery()).filters).toEqual([
      "Discount is greater than 0",
    ]);
  });

  it("should ask before the changed draft closes, and remove the empty step after a discard", async () => {
    await openDraftAndRemoveSavedFilter();

    await userEvent.click(
      screen.getByRole("button", { name: "Remove New filter" }),
    );
    expect(await screen.findByText(CLOSE_MODAL_TITLE)).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Discard changes" }),
    );

    await waitFor(() =>
      expect(screen.queryByTestId("step-filter-0-0")).not.toBeInTheDocument(),
    );
  });
});

describe("Notebook > custom filter pills from the keyboard", () => {
  it("should open a custom filter on Enter, mark the open pill, and focus it again on close", async () => {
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

describe("Notebook > custom filter editor > Ask AI", () => {
  it("should ask AI for a filter, and add the generated filter on Done", async () => {
    const { query, aiRequests, answerAi, getUpdatedQuery } = setup({
      hasAi: true,
    });

    await openNewClause(getFilterStep());
    await askAi("orders with a discount");
    expect(aiRequests).toEqual([
      expect.objectContaining({
        mode: "filter",
        prompt: "orders with a discount",
        metrics: undefined,
        measures: undefined,
      }),
    ]);
    await answerAi({
      status: "generated",
      expression: "[Discount] > 0",
      name: "Discounted orders",
    });
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue("[Discount] > 0");
    await userEvent.click(await screen.findByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    const originalNames = getClauseNames(query);
    expect(getClauseNames(getUpdatedQuery())).toEqual({
      ...originalNames,
      filters: [...originalNames.filters, "Discount is greater than 0"],
    });
  });

  it("should keep the prompt when AI answers with an expression that isn't a filter", async () => {
    const { answerAi, onUpdateQuestion } = setup({ hasAi: true });

    await openNewClause(getFilterStep());
    await askAi("the discount");
    await answerAi({
      status: "generated",
      expression: "[Discount]",
      name: "Discount",
    });

    expect(
      await screen.findByText(/The generated expression doesn't work here/),
    ).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: "Prompt for AI" })).toHaveValue(
      "the discount",
    );
    expect(onUpdateQuestion).not.toHaveBeenCalled();
  });

  it("should open an existing custom filter in code mode", async () => {
    setup({ hasAi: true });

    const input = await openClause(
      getFilterStep(),
      "Subtotal + Tax is greater than 100",
    );

    expect(input).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(
      screen.queryByRole("textbox", { name: "Prompt for AI" }),
    ).not.toBeInTheDocument();
  });
});
