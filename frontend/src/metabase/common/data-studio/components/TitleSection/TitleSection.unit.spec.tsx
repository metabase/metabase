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

  it.each([
    { asRegion: undefined, regionCount: 0 },
    { asRegion: true, regionCount: 1 },
  ])(
    "is a region named by its label only when asked: asRegion $asRegion",
    ({ asRegion, regionCount }) => {
      setup({ label: "Headers", asRegion });
      expect(screen.queryAllByRole("region", { name: "Headers" })).toHaveLength(
        regionCount,
      );
    },
  );

  it.each([
    { withCard: undefined, cardText: "Rows" },
    { withCard: false, cardText: undefined },
  ])(
    "puts its children in a card unless told not to: withCard $withCard",
    ({ withCard, cardText }) => {
      setup({ children: <div>Rows</div>, withCard });
      expect(screen.getByText("Rows")).toBeInTheDocument();
      expect(screen.queryByTestId("title-section-card")?.textContent).toBe(
        cardText,
      );
    },
  );
});
