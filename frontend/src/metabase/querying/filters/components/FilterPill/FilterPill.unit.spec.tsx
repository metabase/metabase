import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { FilterPill } from "./FilterPill";

describe("FilterPill", () => {
  it("renders a semantic button with keyboard activation when clickable without a remove control", async () => {
    const onClick = jest.fn<void, []>();

    renderWithProviders(
      <FilterPill
        variant="dashed"
        data-testid="custom-pill"
        className="extra-class"
        onClick={onClick}
      >
        Created At (required)
      </FilterPill>,
    );

    const button = screen.getByRole("button", {
      name: "Created At (required)",
    });
    expect(button).toHaveAttribute("data-testid", "custom-pill");
    expect(button).toHaveClass("extra-class");

    button.focus();
    await userEvent.keyboard("{Enter}");
    await userEvent.keyboard(" ");
    await userEvent.click(button);

    expect(onClick).toHaveBeenCalledTimes(3);
  });

  it("renders a remove control that stops click propagation and hides it when readOnly", async () => {
    const onClick = jest.fn<void, []>();
    const onRemoveClick = jest.fn<void, []>();

    const { rerender } = renderWithProviders(
      <FilterPill onClick={onClick} onRemoveClick={onRemoveClick}>
        Total &gt; 10
      </FilterPill>,
    );

    await userEvent.click(screen.getByRole("button", { name: "Remove" }));
    expect(onRemoveClick).toHaveBeenCalledTimes(1);
    expect(onClick).not.toHaveBeenCalled();

    rerender(
      <FilterPill onClick={onClick} onRemoveClick={onRemoveClick} readOnly>
        Total &gt; 10
      </FilterPill>,
    );

    expect(
      screen.queryByRole("button", { name: "Remove" }),
    ).not.toBeInTheDocument();
  });
});
