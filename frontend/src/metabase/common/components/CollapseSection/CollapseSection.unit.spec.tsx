import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import { fireEvent, render, screen } from "__support__/ui";

import { CollapseSection } from "./CollapseSection";

type SetupOpts = Omit<ComponentProps<typeof CollapseSection>, "children">;

function setup({
  header = "Collapse Header",
  initialState = "collapsed",
  ...props
}: SetupOpts = {}) {
  return render(
    <CollapseSection header={header} initialState={initialState} {...props}>
      <p>Inside Text</p>
    </CollapseSection>,
  );
}

describe("CollapseSection", () => {
  it("hides content", () => {
    setup({ initialState: "collapsed" });
    expect(screen.queryByText("Inside Text")).not.toBeInTheDocument();
  });

  it("can render in expanded state", () => {
    setup({ initialState: "expanded" });
    expect(screen.queryByText("Inside Text")).toBeVisible();
  });

  it("shows header", () => {
    setup({ header: "Header" });
    expect(screen.getByText("Header")).toBeInTheDocument();
    expect(screen.getByLabelText("chevronright icon")).toBeInTheDocument();
  });

  it("expands content when header is clicked", () => {
    setup();

    fireEvent.click(screen.getByText("Collapse Header"));

    expect(screen.getByText("Inside Text")).toBeInTheDocument();
    expect(screen.getByText("Inside Text")).toBeVisible();
  });

  it("expands content when icon is clicked", () => {
    setup();

    fireEvent.click(screen.getByLabelText("chevronright icon"));

    expect(screen.getByText("Inside Text")).toBeInTheDocument();
    expect(screen.getByText("Inside Text")).toBeVisible();
  });

  it("toggles with Space when the disclosure has focus", async () => {
    setup();
    await userEvent.tab();
    const button = screen.getByRole("button", { name: /Collapse Header/ });
    expect(button).toHaveFocus();
    await userEvent.keyboard(" ");
    expect(button).toHaveAttribute("aria-expanded", "true");
    expect(screen.getByText("Inside Text")).toBeVisible();
    await userEvent.keyboard(" ");
    expect(screen.queryByText("Inside Text")).not.toBeInTheDocument();
  });

  it("does not toggle when a keyboard user activates the right action", async () => {
    const onAction = jest.fn<void, []>();
    setup({ rightAction: <button onClick={onAction}>Configure</button> });
    await userEvent.tab();
    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Configure" })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onAction).toHaveBeenCalledTimes(1);
    expect(screen.queryByText("Inside Text")).not.toBeInTheDocument();
  });

  it("collapses content when header is clicked", () => {
    setup({ initialState: "expanded" });
    fireEvent.click(screen.getByText("Collapse Header"));
    expect(screen.queryByText("Inside Text")).not.toBeInTheDocument();
  });

  it("collapses content when icon is clicked", () => {
    setup({ initialState: "expanded" });
    fireEvent.click(screen.getByLabelText("chevrondown icon"));
    expect(screen.queryByText("Inside Text")).not.toBeInTheDocument();
  });

  it("renders custom header", () => {
    setup({ header: <h1>Custom Header</h1> });
    expect(screen.getByText("Custom Header")).toBeInTheDocument();
  });

  it("uses different icons for 'up-down' icon variant", async () => {
    setup({ iconVariant: "up-down" });
    expect(screen.getByLabelText("chevrondown icon")).toBeInTheDocument();
    await userEvent.click(screen.getByLabelText("chevrondown icon"));
    expect(screen.getByLabelText("chevronup icon")).toBeInTheDocument();
  });
});
