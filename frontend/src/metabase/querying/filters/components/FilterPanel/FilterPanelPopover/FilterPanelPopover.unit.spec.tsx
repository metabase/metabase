import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { setupDatabaseEndpoints } from "__support__/server-mocks";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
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
    setQuery = setCurrentQuery;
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

  return { query, onChange, onOutsideAction, getUpdatedQuery, setHostQuery };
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

function queryEditor() {
  return screen.queryByTestId("expression-editor");
}

describe("FilterPanelPopover > custom filter formula", () => {
  it("should open a custom filter in the formula editor with Done and no Run", async () => {
    setup();

    const input = await openFilter("Subtotal + Tax is greater than 100");

    expect(input).toHaveValue("[Subtotal] + [Tax] > 100");
    expect(screen.getByText("Custom Expression")).toBeInTheDocument();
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

    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal] + [Tax] > 200");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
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
    const { query, getUpdatedQuery } = setup();
    const [name] = getFilterNames(query, 1);

    const input = await openFilter(name);
    await typeFormula(input, "[Count] * 2 > 20");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    const updatedQuery = getUpdatedQuery();
    expect(getFilterNames(updatedQuery, 0)).toEqual(getFilterNames(query, 0));
    expect(getFilterNames(updatedQuery, 1)).not.toEqual(
      getFilterNames(query, 1),
    );
  });

  it("should format and apply an unformatted formula on the first Done", async () => {
    const { onChange, getUpdatedQuery } = setup();

    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal]+[Tax]>200");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(getFilterNames(getUpdatedQuery(), 0)).toEqual([
      "Quantity is greater than 2",
      "Subtotal + Tax is greater than 200",
    ]);
  });

  it("should keep an invalid formula open with its error, and not change the question", async () => {
    const { onChange } = setup();

    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal] + [Tax]");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(await screen.findByRole("alert")).toBeInTheDocument();
    expect(input).toHaveValue("[Subtotal] + [Tax]");
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should check the formula on Mod+Enter without applying it", async () => {
    const { onChange } = setup();

    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal]+[Tax]>200");
    await userEvent.keyboard("{Control>}{Enter}{/Control}");

    await waitFor(() => expect(input).toHaveValue("[Subtotal] + [Tax] > 200"));
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should close on Done without changing the question when the formula is unchanged", async () => {
    const { onChange } = setup();

    await openFilter("Subtotal + Tax is greater than 100");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should go back to the column list from the header without changing the question", async () => {
    const { onChange } = setup();

    await openFilter("Subtotal + Tax is greater than 100");
    await userEvent.click(screen.getByText("Custom Expression"));

    expect(await screen.findByPlaceholderText("Find...")).toBeInTheDocument();
    expect(queryEditor()).not.toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should apply to the opened filter after the host moves another filter into its pill", async () => {
    const { query, setHostQuery, getUpdatedQuery } = setup();
    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal] + [Tax] > 200");

    const [quantityFilter, customFilter] = Lib.filters(query, 0);
    setHostQuery(Lib.swapClauses(query, 0, quantityFilter, customFilter));
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(getFilterNames(getUpdatedQuery(), 0)).toEqual([
      "Subtotal + Tax is greater than 200",
      "Quantity is greater than 2",
    ]);
  });

  it("should keep the picker on the opened filter after the host moves another filter into its pill", async () => {
    const { query, setHostQuery } = setup();
    await openFilter("Subtotal + Tax is greater than 100");

    const [quantityFilter, customFilter] = Lib.filters(query, 0);
    setHostQuery(Lib.swapClauses(query, 0, quantityFilter, customFilter));
    await userEvent.click(screen.getByText("Custom Expression"));

    expect(await screen.findByLabelText("Quantity")).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("should not change the query when the opened filter is gone", async () => {
    const { query, onChange, setHostQuery } = setup();
    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal] + [Tax] > 200");

    const [, customFilter] = Lib.filters(query, 0);
    setHostQuery(Lib.removeClause(query, 0, customFilter));
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() => expect(queryEditor()).not.toBeInTheDocument());
    expect(onChange).not.toHaveBeenCalled();
  });

  it("should ask before an outside action drops a changed formula", async () => {
    const { onChange, onOutsideAction } = setup();
    const input = await openFilter("Subtotal + Tax is greater than 100");
    await typeFormula(input, "[Subtotal] + [Tax] > 200");

    act(() => screen.getByRole("button", { name: "Outside action" }).focus());
    await userEvent.keyboard("{Enter}");

    expect(
      await screen.findByText("Keep editing your custom expression?"),
    ).toBeInTheDocument();
    expect(onOutsideAction).not.toHaveBeenCalled();
    await userEvent.click(screen.getByRole("button", { name: "Keep editing" }));
    expect(
      await screen.findByTestId("custom-expression-query-editor"),
    ).toHaveValue("[Subtotal] + [Tax] > 200");
    expect(onChange).not.toHaveBeenCalled();
  });
});
