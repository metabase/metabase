import { render, screen } from "__support__/ui";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = 7;

function setup() {
  const distort = makeDistortionCallback(PLUGIN_ID);

  const { container } = render(
    <div data-testid="host">
      <p>host</p>
    </div>,
  );

  return {
    container,
    host: screen.getByTestId("host"),
    /** Calls a browser function the way a plugin does, through the sandbox. */
    call: <T,>(native: object, thisArg: unknown, ...args: unknown[]): T => {
      // the sandbox returns an object, which is callable when it gets a function
      const fn = distort(native) as (...args: unknown[]) => T;
      return fn.apply(thisArg, args);
    },
    isHidden: (node: Node) => distort(node) !== node,
  };
}

describe("plugin sandbox nodes off the page", () => {
  it("hides the host's nodes, which can lead to a guest token", () => {
    const { container, host, isHidden } = setup();
    const paragraph = screen.getByText("host");

    // what a plugin sees while the host removes a chart
    // eslint-disable-next-line testing-library/no-container -- the host's own element
    container.remove();

    expect(isHidden(host)).toBe(true);
    expect(isHidden(paragraph)).toBe(true);
  });

  it("shows a plugin the nodes that it made, and what is inside of them", () => {
    const { call, isHidden } = setup();
    const { createElement, createTextNode } = Document.prototype;

    const element = call<HTMLElement>(createElement, document, "div");
    element.innerHTML = "<b>bold</b>";
    const bold = element.children[0];
    const text = call<Text>(createTextNode, document, "text");
    const clone = call<Node>(Node.prototype.cloneNode, element, true);
    const range = document.createRange();
    range.selectNodeContents(element);
    const extracted = call<Node>(Range.prototype.extractContents, range);

    expect(isHidden(element)).toBe(false);
    expect(isHidden(bold)).toBe(false);
    expect(isHidden(text)).toBe(false);
    expect(isHidden(clone)).toBe(false);
    expect(isHidden(extracted)).toBe(false);
  });

  it("does not let a plugin move the host's nodes into its own", () => {
    const { call, host } = setup();
    const { createElement } = Document.prototype;
    const { surroundContents } = Range.prototype;
    const element = call<HTMLElement>(createElement, document, "div");
    const range = document.createRange();
    range.selectNodeContents(host);

    expect(() => call(surroundContents, range, element)).toThrow(
      "blocked Range.surroundContents",
    );
    expect(host).toHaveTextContent("host");
    expect(element).toBeEmptyDOMElement();
  });
});
