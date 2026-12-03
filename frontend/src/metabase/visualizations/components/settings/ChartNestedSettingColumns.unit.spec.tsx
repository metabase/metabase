import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import { render, screen } from "__support__/ui";
import { createMockColumn } from "metabase-types/api/mocks";

import { ChartNestedSettingColumns } from "./ChartNestedSettingColumns";

describe("ChartNestedSettingColumns", () => {
  it("opens settings for the focused column after the columns reorder", async () => {
    const orders = createMockColumn({ name: "orders", display_name: "Orders" });
    const revenue = createMockColumn({
      name: "revenue",
      display_name: "Revenue",
    });
    const onShowWidget = jest.fn<
      void,
      Parameters<
        ComponentProps<typeof ChartNestedSettingColumns>["onShowWidget"]
      >
    >();
    const props = {
      id: "column",
      getObjectKey: (column: typeof orders) => column.name,
      onShowWidget,
    };
    const { rerender } = render(
      <ChartNestedSettingColumns {...props} objects={[orders, revenue]} />,
    );

    await userEvent.tab();
    const ordersSettings = screen.getByTestId("Orders-settings-button");
    expect(ordersSettings).toHaveFocus();
    rerender(
      <ChartNestedSettingColumns {...props} objects={[revenue, orders]} />,
    );
    expect(screen.getByTestId("Orders-settings-button")).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onShowWidget).toHaveBeenCalledTimes(1);
    expect(onShowWidget).toHaveBeenCalledWith(
      { id: "column", props: { initialKey: "orders" } },
      ordersSettings,
    );
  });
});
