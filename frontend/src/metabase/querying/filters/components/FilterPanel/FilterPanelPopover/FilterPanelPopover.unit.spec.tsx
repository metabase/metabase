import userEvent from "@testing-library/user-event";
import { useEffect, useState } from "react";

import { setupDatabaseEndpoints } from "__support__/server-mocks";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as Analytics from "metabase/analytics";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { TestFilterSpec } from "metabase-types/api";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { FilterPanel } from "../FilterPanel";

const QUANTITY_FILTER: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "QUANTITY" },
    { type: "literal", value: 2 },
  ],
};

const CUSTOM_FILTER: TestFilterSpec = {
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
};

function createQuery() {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [QUANTITY_FILTER, CUSTOM_FILTER],
        aggregations: [{ type: "operator", operator: "count" }],
        breakouts: [{ type: "column", name: "CREATED_AT", unit: "month" }],
      },
      {
        filters: [
          {
            type: "operator",
            operator: ">",
            args: [
              {
                type: "operator",
                operator: "*",
                args: [
                  { type: "column", name: "count" },
                  { type: "literal", value: 2 },
                ],
              },
              { type: "literal", value: 10 },
            ],
          },
        ],
      },
    ],
  });
}

const CUSTOM_FILTER_NAME = "Subtotal + Tax is greater than 100";
const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";

function getFilterNames(query: Lib.Query, stageIndex: number) {
  return Lib.filters(query, stageIndex).map(
    (filter) => Lib.displayInfo(query, stageIndex, filter).displayName,
  );
}

function setup() {
  const query = createQuery();
  const onChange = jest.fn<void, [Lib.Query]>();
  const onOutsideAction = jest.fn<void, []>();
  let setQuery: (query: Lib.Query) => void = () => undefined;
  setupDatabaseEndpoints(createSampleDatabase());

  function StatefulFilterPanel() {
    const [currentQuery, setCurrentQuery] = useState(query);
    useEffect(() => {
      setQuery = setCurrentQuery;
    }, []);
    return (
      <>
        <FilterPanel
          query={currentQuery}
          onChange={(nextQuery) => {
            onChange(nextQuery);
            setCurrentQuery(nextQuery);
          }}
        />
        <button onClick={onOutsideAction}>Outside action</button>
      </>
    );
  }

  renderWithProviders(<StatefulFilterPanel />);

  function getUpdatedQuery() {
    const [nextQuery] = checkNotNull(onChange.mock.lastCall);
    return nextQuery;
  }

  /** Changes the query from outside, as when the host reorders or removes filters. */
  function setHostQuery(nextQuery: Lib.Query) {
    act(() => setQuery(nextQuery));
  }

  /** Swaps the first two filters, so the standard filter takes the pill of the custom filter. */
  function swapFirstTwoFilters() {
    const [quantityFilter, customFilter] = Lib.filters(query, 0);
    setHostQuery(Lib.swapClauses(query, 0, quantityFilter, customFilter));
  }

  return {
    query,
    onChange,
    onOutsideAction,
    getUpdatedQuery,
    setHostQuery,
    swapFirstTwoFilters,
  };
}

async function openFilter(name: string) {
  await userEvent.click(screen.getByText(name));
  const input = await screen.findByTestId("custom-expression-query-editor");
  await waitFor(() => expect(input).not.toHaveValue(""));
  return input;
}

async function typeFormula(input: HTMLElement, formula: string) {
  await userEvent.clear(input);
  await userEvent.click(input);
  await userEvent.paste(formula);
}

async function editFormula(name: string, formula: string) {
  const input = await openFilter(name);
  await typeFormula(input, formula);
  return input;
}

async function clickDone() {
  await userEvent.click(screen.getByRole("button", { name: "Done" }));
  await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
}

async function goBackToColumnList() {
  await userEvent.click(
    screen.getByRole("button", { name: "Back to the list of columns" }),
  );
}

function queryEditor() {
  return screen.queryByTestId("expression-editor");
}

async function waitForPopoverToClose() {
  await waitFor(() =>
    expect(
      screen.queryByTestId("filter-picker-dropdown"),
    ).not.toBeInTheDocument(),
  );
}

describe("FilterPanelPopover > custom filter analytics", () => {
  const EDITOR_OPENED = {
    event: "custom_expression_editor_opened",
    triggered_from: "question_header_filter",
    event_detail: "edit",
  };

  function setupTracking() {
    return jest.spyOn(Analytics, "trackSimpleEvent").mockClear();
  }

  it("should track an applied filter", async () => {
    const trackSimpleEvent = setupTracking();
    setup();

    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");
    await clickDone();

    expect(trackSimpleEvent.mock.calls).toEqual([
      [EDITOR_OPENED],
      [
        {
          event: "custom_expression_applied",
          triggered_from: "question_header_filter",
          event_detail: "manual",
        },
      ],
    ]);
  });

  it("should not track a filter as applied when only its spaces change", async () => {
    const trackSimpleEvent = setupTracking();
    setup();

    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal]+[Tax]>100");
    await clickDone();

    expect(trackSimpleEvent.mock.calls).toEqual([[EDITOR_OPENED]]);
  });

  it("should track discarded changes only when the user confirms", async () => {
    const trackSimpleEvent = setupTracking();
    setup();
    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");

    await goBackToColumnList();
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(trackSimpleEvent.mock.calls).toEqual([[EDITOR_OPENED]]);

    await goBackToColumnList();
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    expect(trackSimpleEvent.mock.calls).toEqual([
      [EDITOR_OPENED],
      [
        {
          event: "custom_expression_changes_discarded",
          triggered_from: "question_header_filter",
          event_detail: "edit",
        },
      ],
    ]);
  });
});

describe("FilterPanelPopover > custom filter formula", () => {
  it("should open a custom filter in the formula editor with Done and no Run", async () => {
    setup();

    const input = await openFilter(CUSTOM_FILTER_NAME);

    expect(input).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(screen.getByRole("button", { name: "Done" })).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Run" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Open list of expressions" }),
    ).not.toBeInTheDocument();
  });

  it("should apply only the edited filter once on Done, and show it when opened again", async () => {
    const { query, onChange, getUpdatedQuery } = setup();

    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");
    await clickDone();

    expect(onChange).toHaveBeenCalledTimes(1);
    const updatedQuery = getUpdatedQuery();
    expect(getFilterNames(updatedQuery, 0)).toEqual([
      "Quantity is greater than 2",
      "Subtotal + Tax is greater than 200",
    ]);
    expect(getFilterNames(updatedQuery, 1)).toEqual(getFilterNames(query, 1));
    expect(Lib.breakouts(updatedQuery, 0)).toHaveLength(1);
    expect(Lib.aggregations(updatedQuery, 0)).toHaveLength(1);

    const reopenedInput = await openFilter(
      "Subtotal + Tax is greater than 200",
    );
    expect(reopenedInput).toHaveValue("[Subtotal] + [Tax] > 200");
  });

  it("should edit a custom filter of a later stage", async () => {
    const { query, onChange, getUpdatedQuery } = setup();
    const [name] = getFilterNames(query, 1);

    await editFormula(name, "[Count] * 2 > 20");
    await clickDone();

    expect(onChange).toHaveBeenCalledTimes(1);
    const updatedQuery = getUpdatedQuery();
    expect(getFilterNames(updatedQuery, 0)).toEqual(getFilterNames(query, 0));
    expect(getFilterNames(updatedQuery, 1)).toEqual([
      "Count × 2 is greater than 20",
    ]);
  });

  it("should format and apply an unformatted formula on the first Done", async () => {
    const { onChange, getUpdatedQuery } = setup();

    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal]+[Tax]>200");
    await clickDone();

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(getFilterNames(getUpdatedQuery(), 0)).toEqual([
      "Quantity is greater than 2",
      "Subtotal + Tax is greater than 200",
    ]);
  });

  it("should keep an invalid formula open with its error, and not change the question", async () => {
    const { onChange } = setup();

    const input = await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax]");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(input).toHaveValue("[Subtotal] + [Tax]");
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should check the formula on Mod+Enter without applying it", async () => {
    const { onChange } = setup();

    const input = await editFormula(CUSTOM_FILTER_NAME, "[Subtotal]+[Tax]>200");
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    await waitFor(() => expect(input).toHaveValue("[Subtotal] + [Tax] > 200"));
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should close on Done without changing the question when the formula is unchanged", async () => {
    const { onChange } = setup();

    await openFilter(CUSTOM_FILTER_NAME);
    await clickDone();

    expect(onChange).not.toHaveBeenCalled();
  });

  it("should go back to the column list on Back without changing the question", async () => {
    const { onChange } = setup();

    await openFilter(CUSTOM_FILTER_NAME);
    await goBackToColumnList();

    expect(await screen.findByPlaceholderText("Find...")).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should apply to the opened filter after the host moves another filter into its pill", async () => {
    const { onChange, swapFirstTwoFilters, getUpdatedQuery } = setup();
    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");

    swapFirstTwoFilters();
    await clickDone();

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(getFilterNames(getUpdatedQuery(), 0)).toEqual([
      "Subtotal + Tax is greater than 200",
      "Quantity is greater than 2",
    ]);
  });

  it("should open a function template from the column list in the expression widget", async () => {
    setup();
    await openFilter(CUSTOM_FILTER_NAME);
    await goBackToColumnList();

    await userEvent.type(
      await screen.findByPlaceholderText("Find..."),
      "contains",
    );
    await userEvent.click(await screen.findByText("contains"));

    expect(
      await screen.findByRole("button", { name: "Function browser" }),
    ).toBeInTheDocument();
  });

  it("should keep the picker on the opened filter after the host moves another filter into its pill", async () => {
    const { swapFirstTwoFilters } = setup();
    await openFilter(CUSTOM_FILTER_NAME);

    swapFirstTwoFilters();
    await goBackToColumnList();

    expect(await screen.findByLabelText("Quantity")).toHaveAttribute(
      "aria-selected",
      "false",
    );
    await userEvent.click(
      screen.getByRole("button", { name: /Custom Expression/ }),
    );
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue("[Subtotal] + [Tax] > 100");
  });

  it("should not change the query when the opened filter is gone", async () => {
    const { query, onChange, setHostQuery } = setup();
    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");

    const [, customFilter] = Lib.filters(query, 0);
    setHostQuery(Lib.removeClause(query, 0, customFilter));
    await clickDone();

    expect(onChange).not.toHaveBeenCalled();
  });

  it("should ask before an outside action drops a changed formula, and apply it on Done after Keep editing", async () => {
    const { onChange, onOutsideAction, getUpdatedQuery } = setup();
    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");

    await userEvent.click(
      screen.getByRole("button", { name: "Outside action" }),
    );

    expect(await screen.findByText(CLOSE_MODAL_TITLE)).toBeInTheDocument();
    expect(onOutsideAction).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole("button", { name: "Keep editing" }));
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue("[Subtotal] + [Tax] > 200");
    expect(onChange).not.toHaveBeenCalled();

    await clickDone();
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(getFilterNames(getUpdatedQuery(), 0)).toContain(
      "Subtotal + Tax is greater than 200",
    );
  });

  it("should close the popover on Discard without changing the question or running the outside action", async () => {
    const { onChange, onOutsideAction } = setup();
    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");

    await userEvent.click(
      screen.getByRole("button", { name: "Outside action" }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitForPopoverToClose();
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
    expect(onOutsideAction).not.toHaveBeenCalled();
  });

  it("should close an unchanged formula on Escape without asking", async () => {
    const { onChange } = setup();
    await openFilter(CUSTOM_FILTER_NAME);

    await userEvent.keyboard("{Escape}");

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should ask on Escape before it drops a changed formula", async () => {
    const { onChange } = setup();
    const input = await editFormula(
      CUSTOM_FILTER_NAME,
      "[Subtotal] + [Tax] > 200",
    );

    await userEvent.keyboard("{Escape}");

    const modal = await screen.findByRole("dialog", {
      name: CLOSE_MODAL_TITLE,
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Subtotal] + [Tax] > 200");
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should ask on Back before it drops a changed formula, and go to the column list on Discard", async () => {
    const { onChange } = setup();
    const input = await editFormula(
      CUSTOM_FILTER_NAME,
      "[Subtotal] + [Tax] > 200",
    );

    await goBackToColumnList();
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );
    expect(input).toHaveValue("[Subtotal] + [Tax] > 200");

    await goBackToColumnList();
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );
    expect(await screen.findByPlaceholderText("Find...")).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should close the popover on Discard of an outside action after Keep editing on Back", async () => {
    const { onChange, onOutsideAction } = setup();
    await editFormula(CUSTOM_FILTER_NAME, "[Subtotal] + [Tax] > 200");
    await goBackToColumnList();
    await userEvent.click(
      await screen.findByRole("button", { name: "Keep editing" }),
    );

    await userEvent.click(
      screen.getByRole("button", { name: "Outside action" }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Discard changes" }),
    );

    await waitForPopoverToClose();
    expect(onChange).not.toHaveBeenCalled();
    expect(onOutsideAction).not.toHaveBeenCalled();
  });
});

describe("FilterPanelPopover > standard filter", () => {
  it("should edit a standard filter in its own picker and apply it once", async () => {
    const { onChange, getUpdatedQuery } = setup();

    await userEvent.click(screen.getByText("Quantity is greater than 2"));
    const input = await screen.findByPlaceholderText("Enter a number");
    await userEvent.clear(input);
    await userEvent.type(input, "5");
    await userEvent.click(
      screen.getByRole("button", { name: "Update filter" }),
    );

    await waitForPopoverToClose();
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(getFilterNames(getUpdatedQuery(), 0)).toEqual([
      "Quantity is greater than 5",
      CUSTOM_FILTER_NAME,
    ]);
  });
});
