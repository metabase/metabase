import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { RightClickPopover } from "./RightClickPopover";

describe("RightClickPopover", () => {
  it("makes both selection actions available from the keyboard", async () => {
    const runQuery = jest.fn<void, []>();
    const saveSnippet = jest.fn<void, []>();
    renderWithProviders(
      <RightClickPopover
        isOpen
        canSaveSnippets
        target={() => document.body}
        runQuery={runQuery}
        openSnippetModalWithSelectedText={saveSnippet}
      />,
    );

    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Run selection" })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(runQuery).toHaveBeenCalledTimes(1);

    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Save as snippet" }),
    ).toHaveFocus();
    await userEvent.keyboard(" ");
    expect(saveSnippet).toHaveBeenCalledTimes(1);
  });
});
