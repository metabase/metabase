import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { renderWithProviders, screen } from "__support__/ui";

import { CronExpressionInput } from "./CronExpressionInput";

interface TestCronExpressionInputProps {
  onBlurChange: (value: string) => void;
}

function TestCronExpressionInput({
  onBlurChange,
}: TestCronExpressionInputProps) {
  const [value, setValue] = useState("");
  return (
    <CronExpressionInput
      value={value}
      onChange={setValue}
      onBlurChange={onBlurChange}
      getExplainMessage={(cronExplanation) => `Runs ${cronExplanation}`}
    />
  );
}

const setup = () => {
  const onBlurChange = jest.fn<void, [string]>();
  renderWithProviders(<TestCronExpressionInput onBlurChange={onBlurChange} />);
  return { onBlurChange };
};

describe("CronExpressionInput", () => {
  it("should call onBlurChange with single spaces between the fields", async () => {
    const { onBlurChange } = setup();

    await userEvent.type(screen.getByRole("textbox"), " 0  9 * * ? ");
    await userEvent.tab();

    expect(screen.getByRole("textbox")).toHaveValue(" 0  9 * * ? ");
    expect(onBlurChange.mock.calls).toEqual([["0 0 9 * * ? *"]]);
  });

  it("should not call onBlurChange for an invalid expression", async () => {
    const { onBlurChange } = setup();

    await userEvent.type(screen.getByRole("textbox"), "0 9 * *");
    await userEvent.tab();

    expect(screen.getByText("Invalid cron expression")).toBeInTheDocument();
    expect(onBlurChange).not.toHaveBeenCalled();
  });

  it("should explain an expression with a tab between fields", async () => {
    setup();

    await userEvent.click(screen.getByRole("textbox"));
    await userEvent.paste("0\t9 * * ?");

    expect(screen.getByText("Runs at 09:00 AM")).toBeInTheDocument();
  });
});
