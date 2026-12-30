import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";

import { MetabotProvider, useMetabotPrompt } from "../context";

import { DraftProbe } from "./utils";

/** Tells whether two surfaces of omnibot get the same input ref, and explorations another one. */
function InputRefProbe() {
  const first = useMetabotPrompt("omnibot").promptInputRef;
  const second = useMetabotPrompt("omnibot").promptInputRef;
  const other = useMetabotPrompt("explorations").promptInputRef;
  return (
    <output data-testid="input-refs">
      {`same agent: ${first === second}, other agent: ${first === other}`}
    </output>
  );
}

function setup() {
  renderWithProviders(
    <MetabotProvider>
      <DraftProbe agentId="omnibot" label="sidebar" />
      <DraftProbe agentId="omnibot" label="second-surface" />
      <DraftProbe agentId="explorations" label="explorations" />
      <InputRefProbe />
    </MetabotProvider>,
  );
}

describe("Metabot drafts", () => {
  it("keeps one draft for each agent", async () => {
    setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Type in explorations" }),
    );
    expect(screen.getByTestId("explorations-draft")).toHaveTextContent(
      "explorations draft",
    );
    expect(screen.getByTestId("sidebar-draft")).toHaveTextContent("");

    await userEvent.click(
      screen.getByRole("button", { name: "Type in sidebar" }),
    );
    expect(screen.getByTestId("sidebar-draft")).toHaveTextContent(
      "sidebar draft",
    );
    expect(screen.getByTestId("explorations-draft")).toHaveTextContent(
      "explorations draft",
    );
  });

  it("shares the draft between the surfaces of one agent", async () => {
    setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Type in sidebar" }),
    );

    expect(screen.getByTestId("second-surface-draft")).toHaveTextContent(
      "sidebar draft",
    );
  });

  it("gives the surfaces of one agent the same input ref, and other agents another one", () => {
    setup();

    expect(screen.getByTestId("input-refs")).toHaveTextContent(
      "same agent: true, other agent: false",
    );
  });
});
