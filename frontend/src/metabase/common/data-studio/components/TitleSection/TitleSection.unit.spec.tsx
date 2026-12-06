import type { ReactNode } from "react";

import { renderWithProviders, screen } from "__support__/ui";

import { TitleSection } from "./TitleSection";

type SetupOpts = {
  label?: string;
  children?: ReactNode;
  actions?: ReactNode;
  asRegion?: boolean;
};

function setup({
  label = "Default Title",
  children,
  actions,
  asRegion,
}: SetupOpts = {}) {
  renderWithProviders(
    <TitleSection label={label} actions={actions} asRegion={asRegion}>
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
    { asRegion: undefined, regionCount: 0, cardText: "Rows" },
    { asRegion: true, regionCount: 1, cardText: undefined },
  ])(
    "is a region named by its label, with its children out of a card, only when asked: asRegion $asRegion",
    ({ asRegion, regionCount, cardText }) => {
      setup({ label: "Headers", children: <div>Rows</div>, asRegion });
      expect(screen.queryAllByRole("region", { name: "Headers" })).toHaveLength(
        regionCount,
      );
      expect(screen.getByText("Rows")).toBeInTheDocument();
      expect(screen.queryByTestId("title-section-card")?.textContent).toBe(
        cardText,
      );
    },
  );
});
