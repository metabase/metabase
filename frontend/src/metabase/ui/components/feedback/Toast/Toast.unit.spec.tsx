import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { Toast, type ToastProps, type ToastVariant } from "./Toast";

type ToastActionProps = Pick<
  ToastProps,
  "confirmText" | "onConfirm" | "secondaryText" | "onSecondary"
>;

interface SetupOpts {
  variant?: ToastVariant;
  actions?: ToastActionProps;
}

function setup({ variant, actions }: SetupOpts = {}) {
  const onConfirm = jest.fn<void, []>();
  const onSecondary = jest.fn<void, []>();
  const onDismiss = jest.fn<void, []>();
  const defaultActions: ToastActionProps = {
    confirmText: "Retry",
    onConfirm,
    secondaryText: "Details",
    onSecondary,
  };

  render(
    <Toast
      variant={variant}
      message="Something happened"
      {...(actions ?? defaultActions)}
      onDismiss={onDismiss}
    />,
  );

  return { onConfirm, onSecondary, onDismiss };
}

describe("Toast", () => {
  it("renders the neutral variant by default", () => {
    setup();

    expect(screen.getByTestId("toast")).toHaveAttribute(
      "data-variant",
      "neutral",
    );
  });

  it("places the primary action after the secondary action", () => {
    setup();

    expect(
      screen
        .getAllByRole("button", { name: /Retry|Details/ })
        .map((button) => button.textContent),
    ).toEqual(["Details", "Retry"]);
  });

  it("renders a button only when it has both its text and its handler", () => {
    setup({
      actions: { onConfirm: jest.fn<void, []>(), secondaryText: "Details" },
    });

    expect(screen.getByText("Something happened")).toBeInTheDocument();
    expect(screen.getAllByRole("button")).toEqual([
      screen.getByRole("button", { name: "Close" }),
    ]);
  });

  it.each<ToastVariant>(["negative", "warning"])(
    "renders the %s variant with working actions",
    async (variant) => {
      const { onConfirm, onSecondary, onDismiss } = setup({ variant });

      expect(screen.getByTestId("toast")).toHaveAttribute(
        "data-variant",
        variant,
      );
      expect(screen.getByText("Something happened")).toBeInTheDocument();

      await userEvent.click(screen.getByRole("button", { name: "Retry" }));
      expect(onConfirm).toHaveBeenCalledTimes(1);

      await userEvent.click(screen.getByRole("button", { name: "Details" }));
      expect(onSecondary).toHaveBeenCalledTimes(1);

      await userEvent.click(screen.getByRole("button", { name: "Close" }));
      expect(onDismiss).toHaveBeenCalledTimes(1);
    },
  );
});
