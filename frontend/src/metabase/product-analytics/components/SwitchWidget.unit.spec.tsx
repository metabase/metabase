import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { SwitchWidget } from "./SwitchWidget";

interface SetupOpts {
  value: boolean;
}

const setup = ({ value }: SetupOpts) => {
  const onChange = jest.fn<void, [boolean]>();

  renderWithProviders(
    <SwitchWidget
      id="setting"
      value={value}
      label="Show the rest"
      description="Turn this on to see the rest."
      onChange={onChange}
    />,
  );

  return { onChange };
};

describe("SwitchWidget", () => {
  it("names and explains its switch", () => {
    setup({ value: false });

    const input = screen.getByRole("switch", { name: "Show the rest" });

    expect(input).not.toBeChecked();
    expect(input).toHaveAccessibleDescription("Turn this on to see the rest.");
  });

  it("shows the description in the info icon's tooltip, not under the label", async () => {
    setup({ value: false });

    expect(
      screen.queryByText("Turn this on to see the rest."),
    ).not.toBeVisible();

    await userEvent.hover(screen.getByRole("img", { name: "info icon" }));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Turn this on to see the rest.",
    );
  });

  it("doesn't change when the info icon is clicked", async () => {
    const { onChange } = setup({ value: false });

    await userEvent.click(screen.getByRole("img", { name: "info icon" }));

    expect(onChange).not.toHaveBeenCalled();
  });

  it.each([
    { value: false, expected: true },
    { value: true, expected: false },
  ])("gives $expected when clicked at $value", async ({ value, expected }) => {
    const { onChange } = setup({ value });

    await userEvent.click(screen.getByRole("switch"));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith(expected);
  });
});
