import { render, screen } from "__support__/ui";

import { getSafeSandboxDomNode } from "./distortions-dom-read";

const PLUGIN_ID = 7;

describe("getSafeSandboxDomNode", () => {
  it("hides an element of the host's React tree that is off the page, as it can lead to a guest token", () => {
    const { container } = render(<div data-testid="host">host</div>);
    const host = screen.getByTestId("host");

    // what a plugin gets from `parentElement` while the host removes its chart,
    // or after it empties the document
    // eslint-disable-next-line testing-library/no-container -- the host's own element
    container.remove();

    const safeNode = getSafeSandboxDomNode(host, PLUGIN_ID);
    expect(safeNode).not.toBe(host);
    expect(safeNode).toHaveAttribute("data-plugin-sandbox-decoy", "true");
  });

  it("gives a plugin its own elements before it adds them to the page", () => {
    const element = document.createElement("div");

    expect(getSafeSandboxDomNode(element, PLUGIN_ID)).toBe(element);
  });
});
