import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import {
  type RequiredFilterState,
  getRequiredFilterState,
} from "metabase/querying/required-filter";
import { createNewRequiredFilterQuestion } from "metabase/querying/required-filter/test-utils";
import type * as Lib from "metabase-lib";
import type { Table } from "metabase-types/api";

import { FilterPanel } from "./FilterPanel";

type SetupOpts = {
  ordersOpts?: Partial<Table>;
  requiredFilter?: RequiredFilterState;
};

function setup({ ordersOpts, requiredFilter }: SetupOpts = {}) {
  const { question } = createNewRequiredFilterQuestion(ordersOpts);
  const onChange = jest.fn<void, [Lib.Query]>();

  renderWithProviders(
    <FilterPanel
      query={question.query()}
      requiredFilter={requiredFilter ?? getRequiredFilterState(question, null)}
      onChange={onChange}
    />,
  );

  return { onChange };
}

function getPill(name: string) {
  return screen
    .getAllByTestId("filter-pill")
    .find((pill) => within(pill).queryByText(name) != null);
}

describe("FilterPanel", () => {
  it("shows the required filter with no remove control, and the segment with one", () => {
    setup();
    const requiredPill = getPill("Created At is in the previous 30 days");
    const segmentPill = getPill("Big orders");
    expect(requiredPill).toBeDefined();
    expect(
      requiredPill && within(requiredPill).queryByLabelText("Remove"),
    ).toBeNull();
    expect(
      segmentPill && within(segmentPill).getByLabelText("Remove"),
    ).toBeInTheDocument();
  });

  it("allows removing the filter when the rule is not enforced (pre-existing question)", () => {
    setup({ requiredFilter: { isEnforced: false, violation: null } });
    const requiredPill = getPill("Created At is in the previous 30 days");
    expect(
      requiredPill && within(requiredPill).getByLabelText("Remove"),
    ).toBeInTheDocument();
  });

  it("does not let a locked required filter reach column search", async () => {
    setup();
    await userEvent.click(
      screen.getByText("Created At is in the previous 30 days"),
    );

    await userEvent.click(await screen.findByLabelText("Back"));

    await waitFor(() =>
      expect(screen.queryByLabelText("Back")).not.toBeInTheDocument(),
    );
    expect(screen.queryByPlaceholderText("Find...")).not.toBeInTheDocument();
  });

  it("lets a required filter switch columns when the rule is not enforced", async () => {
    setup({ requiredFilter: { isEnforced: false, violation: null } });
    await userEvent.click(
      screen.getByText("Created At is in the previous 30 days"),
    );

    await userEvent.click(await screen.findByLabelText("Back"));
    await userEvent.click(await screen.findByLabelText("Back"));

    expect(await screen.findByPlaceholderText("Find...")).toBeInTheDocument();
  });

  it("renders a required filter placeholder pill when the query has a violation and adds the filter on apply", async () => {
    const { onChange } = setup({
      ordersOpts: { required_filter_default: null, default_segment_id: null },
    });

    const pill = screen.getByTestId("required-filter-pill");
    expect(pill).toHaveTextContent("Created At (required)");

    await userEvent.click(pill);
    expect(
      await screen.findByTestId("filter-picker-dropdown"),
    ).toBeInTheDocument();
    await userEvent.click(await screen.findByRole("button", { name: "Today" }));

    expect(onChange).toHaveBeenCalledTimes(1);
  });
});
