import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, waitFor, within } from "__support__/ui";

import { TurnOffButton } from "./TurnOffButton";

type SetupOpts = {
  hasNonDefaultWorktrees?: boolean;
};

function setup({ hasNonDefaultWorktrees = false }: SetupOpts = {}) {
  renderWithProviders(
    <TurnOffButton hasNonDefaultWorktrees={hasNonDefaultWorktrees} />,
  );
}

describe("TurnOffButton", () => {
  it("is disabled, with the reason in a tooltip, while a worktree exists", async () => {
    setup({ hasNonDefaultWorktrees: true });
    const button = screen.getByRole("button", {
      name: "Turn off git integration",
    });

    expect(button).toBeDisabled();
    await userEvent.hover(button);

    expect(
      await screen.findByRole("tooltip", {
        name: "Delete the worktrees first",
      }),
    ).toBeInTheDocument();
  });

  it("has no tooltip without worktrees", async () => {
    setup();
    const button = screen.getByRole("button", {
      name: "Turn off git integration",
    });

    expect(button).toBeEnabled();
    await userEvent.hover(button);

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("closes the confirmation when it is canceled", async () => {
    setup();
    await userEvent.click(
      screen.getByRole("button", { name: "Turn off git integration" }),
    );
    const modal = await screen.findByRole("dialog", {
      name: "Turn off git integration?",
    });

    await userEvent.click(
      within(modal).getByRole("button", { name: "Cancel" }),
    );

    await waitFor(() => expect(modal).not.toBeInTheDocument());
  });
});
