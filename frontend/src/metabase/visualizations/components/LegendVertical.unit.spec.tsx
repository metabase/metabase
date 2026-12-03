import userEvent from "@testing-library/user-event";

import { render, screen, within } from "__support__/ui";
import { LegendVertical } from "metabase/visualizations/components/LegendVertical";

import { LegendHorizontal } from "./LegendHorizontal";

it.each([
  ["horizontal", LegendHorizontal],
  ["vertical", LegendVertical],
] as const)(
  "keeps keyboard focus on the same series when the %s legend reorders",
  async (_direction, Legend) => {
    const { rerender } = render(
      <Legend titles={["Orders", "Revenue"]} colors={["red", "blue"]} />,
    );
    await userEvent.tab();
    expect(
      within(screen.getByTestId("legend-item-Orders")).getByRole("button"),
    ).toHaveFocus();

    rerender(
      <Legend titles={["Revenue", "Orders"]} colors={["blue", "red"]} />,
    );
    expect(
      within(screen.getByTestId("legend-item-Orders")).getByRole("button"),
    ).toHaveFocus();
  },
);

describe("LegendVertical", () => {
  it("should render string titles correctly", () => {
    render(<LegendVertical titles={["Hello"]} colors={["red"]} />);
    expect(screen.getByText("Hello")).toBeInTheDocument();
  });

  it("should render array titles correctly", () => {
    render(<LegendVertical titles={[["Hello", "world"]]} colors={["red"]} />);
    expect(screen.getByText("Hello")).toBeInTheDocument();
    expect(screen.getByText("world")).toBeInTheDocument();
  });
});
