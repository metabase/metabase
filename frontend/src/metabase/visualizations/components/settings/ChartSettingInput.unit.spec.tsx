import type { ComponentProps } from "react";

import { act, fireEvent, render, screen } from "__support__/ui";

import { ChartSettingInput } from "./ChartSettingInput";

describe("ChartSettingInput", () => {
  const setup = (props: ComponentProps<typeof ChartSettingInput>) => {
    const { rerender } = render(<ChartSettingInput {...props} />);

    return { rerender };
  };

  it("should call onChange when the input is blurred", () => {
    const onChange = jest.fn();

    setup({
      value: "",
      placeholder: "Placeholder",
      onChange,
    });

    const input = screen.getByPlaceholderText("Placeholder");
    input.focus();
    fireEvent.change(input, { target: { value: "New Value" } });
    input.blur();

    expect(onChange).toHaveBeenCalledWith("New Value");
  });

  it('should not call onChange when the input is blurred with the same value as the "value" prop', () => {
    const onChange = jest.fn();

    setup({
      value: "Initial Value",
      placeholder: "Placeholder",
      onChange,
    });

    const input = screen.getByPlaceholderText("Placeholder");
    input.focus();
    fireEvent.change(input, { target: { value: "Initial Value" } });
    input.blur();

    expect(onChange).not.toHaveBeenCalled();
  });

  it("does not publish an obsolete draft after the displayed value changes", () => {
    jest.useFakeTimers();
    try {
      const onChange = jest.fn<void, [string]>();
      const { rerender } = setup({
        value: "First",
        placeholder: "Label",
        onChange,
      });
      const input = screen.getByRole("textbox");
      fireEvent.change(input, { target: { value: "Draft" } });

      rerender(
        <ChartSettingInput
          value="Replacement"
          placeholder="Label"
          onChange={onChange}
        />,
      );
      expect(input).toHaveValue("Replacement");
      act(() => jest.runOnlyPendingTimers());
      expect(onChange).not.toHaveBeenCalled();
    } finally {
      jest.useRealTimers();
    }
  });

  it("does not publish a deleted range's queued draft", () => {
    jest.useFakeTimers();
    try {
      const onChange = jest.fn<void, [string]>();
      const { unmount } = render(
        <ChartSettingInput
          value="First"
          placeholder="Label"
          onChange={onChange}
        />,
      );
      fireEvent.change(screen.getByRole("textbox"), {
        target: { value: "Draft" },
      });
      unmount();
      act(() => jest.runOnlyPendingTimers());
      expect(onChange).not.toHaveBeenCalled();
    } finally {
      jest.useRealTimers();
    }
  });

  it("should update when the value prop changes", () => {
    const onChange = jest.fn();

    const { rerender } = setup({
      value: "Initial Value",
      placeholder: "Placeholder",
      onChange,
    });

    const input = screen.getByPlaceholderText("Placeholder");
    expect(input).toHaveValue("Initial Value");

    rerender(
      <ChartSettingInput
        value="New Value"
        placeholder="Placeholder"
        onChange={onChange}
      />,
    );

    expect(input).toHaveValue("New Value");

    expect(onChange).not.toHaveBeenCalled();
  });

  it("should not call onChange when value prop is undefined and blurring without changes (SEM-359)", () => {
    const onChange = jest.fn();

    setup({
      value: undefined,
      placeholder: "Placeholder",
      onChange,
    });

    const input = screen.getByPlaceholderText("Placeholder");
    input.focus();
    input.blur();

    expect(onChange).not.toHaveBeenCalled();
  });
});
