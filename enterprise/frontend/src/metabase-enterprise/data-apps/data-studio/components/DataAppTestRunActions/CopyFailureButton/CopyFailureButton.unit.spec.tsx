import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { CopyFailureButton } from "./CopyFailureButton";

const PROMPT =
  'Fix the failing test "Has an owner" in the "Project Linter" data app.';

function setup() {
  const writeText = jest.mocked(navigator.clipboard.writeText).mockClear();
  renderWithProviders(<CopyFailureButton text={PROMPT} />, {
    withUndos: true,
  });
  return {
    writeText,
    button: screen.getByRole("button", { name: "Copy prompt to fix" }),
  };
}

describe("CopyFailureButton", () => {
  it("copies on keyboard activation and waits for the clipboard before confirming", async () => {
    const { writeText, button } = setup();
    const pending = defer<void>();
    writeText.mockReturnValueOnce(pending.promise);
    expect(writeText).not.toHaveBeenCalled();

    await userEvent.tab();
    expect(button).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(button).toBeDisabled();
    expect(screen.queryByRole("status")).not.toBeInTheDocument();
    expect(writeText).toHaveBeenCalledTimes(1);
    expect(writeText).toHaveBeenCalledWith(PROMPT);

    pending.resolve();
    expect(await screen.findByRole("status")).toHaveTextContent(
      "Prompt copied",
    );
    expect(button).toBeEnabled();
  });

  it("offers the same prompt for manual copying if the clipboard rejects the write", async () => {
    const { writeText, button } = setup();
    writeText.mockRejectedValueOnce(new Error("Permission denied"));
    await userEvent.click(button);

    expect(
      await screen.findByRole("dialog", { name: "Copy prompt to fix" }),
    ).toBeVisible();
    expect(screen.getByRole("alert")).toHaveTextContent(
      "Couldn’t copy the prompt",
    );
    expect(screen.getByRole("textbox", { name: "Prompt" })).toHaveValue(PROMPT);
    expect(screen.queryByRole("status")).not.toBeInTheDocument();

    await userEvent.keyboard("{Escape}");
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(button).toBeEnabled();
  });
});
