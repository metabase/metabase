import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { ColorRangePopover } from "./ColorRangePopover";

describe("ColorRangePopover", () => {
  it("keeps focus on the chosen color when the palette reorders", async () => {
    const red = "#ff0000";
    const blue = "#0000ff";
    const { rerender } = render(
      <ColorRangePopover initialValue={[blue]} colors={[red, blue]} />,
    );
    await userEvent.tab();
    expect(screen.getByRole("button", { name: red })).toHaveFocus();

    rerender(<ColorRangePopover initialValue={[blue]} colors={[blue, red]} />);
    expect(screen.getByRole("button", { name: red })).toHaveFocus();
  });
});
