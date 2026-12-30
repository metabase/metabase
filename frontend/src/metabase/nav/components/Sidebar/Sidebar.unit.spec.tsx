import { renderWithProviders, screen } from "__support__/ui";

import { Sidebar } from "./Sidebar";

type SetupOpts = {
  isOpen?: boolean;
};

function setup({ isOpen = true }: SetupOpts = {}) {
  renderWithProviders(
    <Sidebar
      side="left"
      isOpen={isOpen}
      aria-hidden={!isOpen}
      data-testid="sidebar"
    >
      Content
    </Sidebar>,
  );
}

describe("Sidebar", () => {
  it("renders its content when open", () => {
    setup();
    expect(screen.getByTestId("sidebar")).toBeVisible();
    expect(screen.getByText("Content")).toBeInTheDocument();
  });

  it("hides its content when closed", () => {
    setup({ isOpen: false });
    expect(screen.getByTestId("sidebar")).not.toBeVisible();
    expect(screen.getByTestId("sidebar")).toHaveAttribute(
      "aria-hidden",
      "true",
    );
  });
});
