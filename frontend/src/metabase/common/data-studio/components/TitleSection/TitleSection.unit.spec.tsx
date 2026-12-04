import type { ReactNode } from "react";

import { renderWithProviders, screen } from "__support__/ui";

import { TitleSection } from "./TitleSection";

type SetupOpts = {
  label?: string;
  children?: ReactNode;
  actions?: ReactNode;
  withCard?: boolean;
  asRegion?: boolean;
};

function setup({
  label = "Default Title",
  children,
  actions,
  withCard,
  asRegion,
}: SetupOpts = {}) {
  renderWithProviders(
    <TitleSection
      label={label}
      actions={actions}
      withCard={withCard}
      asRegion={asRegion}
    >
      {children}
    </TitleSection>,
  );
}

describe("TitleSection", () => {
  it("should render label and children", () => {
    const label = "Custom Title Label";
    const children = <div>Title section content</div>;

    setup({ label, children });

    expect(screen.getByText(label)).toBeInTheDocument();
    expect(screen.getByText("Title section content")).toBeInTheDocument();
  });

  it("should render the actions slot", () => {
    setup({ actions: <button>Create index</button> });

    expect(
      screen.getByRole("button", { name: "Create index" }),
    ).toBeInTheDocument();
  });

  it("isn't a region unless asked to be one, named by its label", () => {
    setup({ label: "Headers" });
    expect(
      screen.queryByRole("region", { name: "Headers" }),
    ).not.toBeInTheDocument();
  });

  it("is a region named by its label when asked", () => {
    setup({ label: "Headers", asRegion: true });
    expect(screen.getByRole("region", { name: "Headers" })).toBeInTheDocument();
  });

  it("puts its children in a card", () => {
    setup({ children: <div>Rows</div> });
    expect(screen.getByTestId("title-section-card")).toHaveTextContent("Rows");
  });

  it("leaves its children out of a card when told to", () => {
    setup({ children: <div>Rows</div>, withCard: false });
    expect(screen.getByText("Rows")).toBeInTheDocument();
    expect(screen.queryByTestId("title-section-card")).not.toBeInTheDocument();
  });
});
