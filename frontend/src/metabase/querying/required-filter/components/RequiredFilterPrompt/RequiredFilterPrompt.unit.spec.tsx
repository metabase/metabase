import userEvent from "@testing-library/user-event";
import type { ReactNode } from "react";
import { c } from "ttag";

import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Text } from "metabase/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { Table } from "metabase-types/api";
import { ORDERS } from "metabase-types/api/mocks/presets";

import { createRequiredFilterFixture } from "../../test-utils";

import { RequiredFilterPrompt } from "./RequiredFilterPrompt";

type SetupOpts = {
  ordersOpts?: Partial<Table>;
  withOnAddFilter?: boolean;
  message?: (columnTrigger: ReactNode) => ReactNode;
};

function setup({
  ordersOpts = {
    required_filter_field_id: ORDERS.TOTAL,
    required_filter_default: null,
  },
  withOnAddFilter = true,
  message = (trigger) =>
    c("{0} is a column name")
      .jt`Add a filter on ${trigger} to run this question`,
}: SetupOpts = {}) {
  const { tableQuery: query } = createRequiredFilterFixture(ordersOpts);
  const violation = checkNotNull(Lib.requiredFilterViolation(query));
  const onAddFilter = jest.fn<void, [Lib.Filterable]>();

  renderWithProviders(
    <>
      <Text c="text-secondary">
        <RequiredFilterPrompt
          query={query}
          violation={violation}
          message={message}
          onAddFilter={withOnAddFilter ? onAddFilter : undefined}
        />
      </Text>
      <button type="button">Outside control</button>
    </>,
  );

  return { query, violation, onAddFilter };
}

describe("RequiredFilterPrompt", () => {
  it("opens the value picker directly without a column list, focuses the input, and applies the filter", async () => {
    const { query, onAddFilter } = setup();

    const trigger = screen.getByRole("button", { name: "Total" });
    expect(trigger).toHaveAttribute("aria-haspopup", "dialog");
    expect(trigger).toHaveAttribute("aria-expanded", "false");
    expect(screen.getByText(/to run this question/)).toHaveTextContent(
      /Add a filter on Total to run this question/,
    );
    await userEvent.click(trigger);

    expect(trigger).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByTestId("number-filter-picker")).toBeInTheDocument();
    expect(
      screen.queryByPlaceholderText("Search for a column…"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Back" }),
    ).not.toBeInTheDocument();

    const minInput = screen.getByPlaceholderText("Min");
    await waitFor(() => expect(minInput).toHaveFocus());

    await userEvent.type(minInput, "10");
    await userEvent.type(screen.getByPlaceholderText("Max"), "100");
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    expect(onAddFilter).toHaveBeenCalledTimes(1);
    const [addedFilter] = onAddFilter.mock.calls[0];
    const nextQuery = Lib.filter(query, 0, addedFilter);
    expect(Lib.requiredFilterViolation(nextQuery)).toBeNull();
    const [stageFilter] = Lib.filters(nextQuery, 0);
    expect(Lib.displayInfo(nextQuery, 0, stageFilter).displayName).toBe(
      "Total is between 10 and 100",
    );

    await waitFor(() =>
      expect(trigger).toHaveAttribute("aria-expanded", "false"),
    );
  });

  it("closes on Escape and returns focus to the trigger button", async () => {
    setup();

    const trigger = screen.getByRole("button", { name: "Total" });
    await userEvent.click(trigger);

    const minInput = screen.getByPlaceholderText("Min");
    await waitFor(() => expect(minInput).toHaveFocus());

    await userEvent.keyboard("{Escape}");

    await waitFor(() =>
      expect(trigger).toHaveAttribute("aria-expanded", "false"),
    );
    await waitFor(() => expect(trigger).toHaveFocus());
  });

  it("closes on outside click without stealing focus back to the trigger", async () => {
    setup();

    const trigger = screen.getByRole("button", { name: "Total" });
    const outsideButton = screen.getByRole("button", {
      name: "Outside control",
    });
    await userEvent.click(trigger);

    const minInput = screen.getByPlaceholderText("Min");
    await waitFor(() => expect(minInput).toHaveFocus());

    await userEvent.click(outsideButton);

    await waitFor(() =>
      expect(trigger).toHaveAttribute("aria-expanded", "false"),
    );
    expect(outsideButton).toHaveFocus();
  });

  it("renders plain text with no trigger button when onAddFilter is omitted", () => {
    setup({ withOnAddFilter: false });

    expect(
      screen.getByText("Add a filter on Total to run this question"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Total" }),
    ).not.toBeInTheDocument();
  });
});
