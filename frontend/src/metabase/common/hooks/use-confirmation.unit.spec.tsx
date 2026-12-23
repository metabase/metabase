import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, waitFor, within } from "__support__/ui";

import { useConfirmation } from "./use-confirmation";

const setup = () => {
  const onConfirm = jest.fn();

  const Harness = () => {
    const { modalContent, show } = useConfirmation();
    return (
      <>
        <button onClick={() => show({ title: "Delete it?", onConfirm })}>
          Delete
        </button>
        {modalContent}
      </>
    );
  };

  renderWithProviders(<Harness />);

  return { onConfirm };
};

const openDialog = async () => {
  await userEvent.click(screen.getByRole("button", { name: "Delete" }));
  return screen.findByTestId("confirm-modal");
};

describe("useConfirmation", () => {
  it.each([
    [
      "Cancel",
      (dialog: HTMLElement) =>
        userEvent.click(within(dialog).getByRole("button", { name: "Cancel" })),
    ],
    ["Escape", () => userEvent.keyboard("{Escape}")],
    [
      "confirming",
      (dialog: HTMLElement) =>
        userEvent.click(
          within(dialog).getByRole("button", { name: "Confirm" }),
        ),
    ],
  ])(
    "returns focus to the element that opened the dialog after %s",
    async (_action, close) => {
      setup();

      await close(await openDialog());

      await waitFor(() => {
        expect(screen.queryByTestId("confirm-modal")).not.toBeInTheDocument();
      });
      expect(screen.getByRole("button", { name: "Delete" })).toHaveFocus();
    },
  );
});
