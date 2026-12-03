import { fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";

import { LegendLabel } from "./LegendLabel";

describe("LegendLabel", () => {
  const setup = (props: Partial<ComponentProps<typeof LegendLabel>> = {}) => {
    const onClick = jest.fn();
    const onFocus = jest.fn();
    const onMouseEnter = jest.fn();

    const { router } = renderWithProviders(
      <Route
        path="/"
        element={
          <LegendLabel
            href="#hello"
            onClick={onClick}
            onFocus={onFocus}
            onMouseEnter={onMouseEnter}
            {...props}
          >
            Test
          </LegendLabel>
        }
      />,
      { withRouter: true, initialRoute: "/" },
    );

    return { router, onClick, onFocus, onMouseEnter };
  };

  it("should be a link when onClick is defined", () => {
    const { onClick } = setup();

    // A hash-only target resolves against the current pathname.
    expect(screen.getByText("Test")).toHaveAttribute("href", "/#hello");

    fireEvent.click(screen.getByText("Test"));
    expect(onClick).toHaveBeenCalled();
  });

  it("activates chart titles without a link from the keyboard", async () => {
    const { onClick, onFocus } = setup({ href: undefined });

    await userEvent.tab();
    expect(screen.getByRole("button", { name: "Test" })).toHaveFocus();
    expect(onFocus).toHaveBeenCalledTimes(1);
    await userEvent.keyboard(" ");
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it("should not be a link when onClick is not defined", () => {
    const { router } = setup({ onClick: undefined });

    expect(screen.getByText("Test")).not.toHaveAttribute("href");
    fireEvent.click(screen.getByText("Test"));
    expect(router?.location.pathname).toBe("/");
    expect(router?.location.hash).toBe("");
  });
});
