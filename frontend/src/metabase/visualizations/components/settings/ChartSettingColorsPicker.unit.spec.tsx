import userEvent from "@testing-library/user-event";

import { render, screen, within } from "__support__/ui";
import { color } from "metabase/ui/colors";

import { ChartSettingColorsPicker } from "./ChartSettingColorsPicker";

describe("ChartSettingColorsPicker", () => {
  it("applies a color to the series whose picker was opened even after reordering", async () => {
    const value = { orders: color("core-brand"), returns: color("accent2") };
    const onChange = jest.fn<void, [Record<string, string>]>();
    const { rerender } = render(
      <ChartSettingColorsPicker
        value={value}
        seriesValues={["orders", "returns"]}
        seriesTitles={["Orders", "Returns"]}
        onChange={onChange}
      />,
    );
    await userEvent.click(screen.getByLabelText(value.orders));
    expect(await screen.findByRole("dialog")).toBeVisible();

    rerender(
      <ChartSettingColorsPicker
        value={value}
        seriesValues={["returns", "orders"]}
        seriesTitles={["Returns", "Orders"]}
        onChange={onChange}
      />,
    );
    await userEvent.click(
      within(screen.getByRole("dialog")).getByLabelText(color("accent1")),
    );

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith({
      ...value,
      orders: color("accent1"),
    });
  });
});
