import userEvent from "@testing-library/user-event";

import { act, renderWithProviders, screen } from "__support__/ui";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";

import { ColumnInput } from "./ColumnInput";

it("keeps the picker open when it is reopened quickly after selecting a column", async () => {
  jest.useFakeTimers();
  try {
    const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);
    const onChange = jest.fn<void, [Lib.ColumnMetadata | null]>();
    renderWithProviders(
      <ColumnInput
        query={query}
        stageIndex={0}
        columns={Lib.expressionableColumns(query, 0)}
        label="First column"
        value={null}
        onChange={onChange}
      />,
    );

    const trigger = screen.getByTestId("column-input");
    await user.click(trigger);
    expect(trigger).toHaveAttribute("aria-expanded", "true");
    const option = screen.getByText("Total", { exact: true });
    await user.click(option);
    expect(onChange).toHaveBeenCalledTimes(1);
    expect(trigger).toHaveAttribute("aria-expanded", "false");

    await user.click(trigger);
    expect(trigger).toHaveAttribute("aria-expanded", "true");
    await act(async () => jest.advanceTimersByTimeAsync(100));
    expect(trigger).toHaveAttribute("aria-expanded", "true");
  } finally {
    jest.useRealTimers();
  }
});
