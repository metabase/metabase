import { renderWithProviders, screen } from "__support__/ui";

import type { DrillBuild } from "../use-analysis";

import { DrillModal } from "./DrillModal";

type SetupOpts = {
  drill: DrillBuild;
};

const setup = ({ drill }: SetupOpts) => {
  renderWithProviders(
    <DrillModal
      title="People active on 6 days"
      drill={drill}
      vizSettings={{}}
      onClose={jest.fn()}
    />,
  );
};

describe("DrillModal", () => {
  it("shows why the drill's query couldn't be built", () => {
    setup({ drill: { error: new Error("The planner can't drill here") } });

    expect(
      screen.getByRole("dialog", { name: "People active on 6 days" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText("The planner can't drill here"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Open as a SQL question" }),
    ).not.toBeInTheDocument();
  });

  it("falls back to a generic message for an error without one", () => {
    setup({ drill: { error: null } });

    expect(screen.getByText("Something went wrong")).toBeInTheDocument();
  });
});
