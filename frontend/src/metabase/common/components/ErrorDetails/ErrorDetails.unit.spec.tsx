import userEvent from "@testing-library/user-event";

import { render, screen } from "__support__/ui";

import { ErrorDetails } from "./ErrorDetails";

const setup = (propOverrides?: object) => {
  render(<ErrorDetails details={{ message: "uhoh" }} {...propOverrides} />);
};

describe("ErrorDetails", () => {
  it("should render string errors", async () => {
    setup({ details: "Oh no!" });
    await userEvent.click(screen.getByText("Show error details"));

    expect(await screen.findByText("Oh no!")).toBeVisible();
  });

  it("should render message property errors", async () => {
    setup({ details: { message: "Oh no!" } });
    await userEvent.click(screen.getByText("Show error details"));

    expect(await screen.findByText("Oh no!")).toBeVisible();
  });

  it("toggles details with the keyboard", async () => {
    setup({ details: { message: "Oh no!" } });
    const details = screen.getByText("Oh no!");
    expect(details).not.toBeVisible();

    await userEvent.tab();
    expect(
      screen.getByRole("button", { name: "Show error details" }),
    ).toHaveFocus();
    await userEvent.keyboard("{Enter}");

    expect(details).toBeVisible();
    expect(
      screen.getByRole("button", { name: "Hide error details" }),
    ).toHaveAttribute("aria-expanded", "true");

    await userEvent.keyboard(" ");
    expect(details).not.toBeVisible();
  });
});
