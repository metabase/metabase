import { render, screen } from "__support__/ui";
import { getNextId } from "__support__/utils";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = getNextId();

function setup() {
  const distort = makeDistortionCallback(PLUGIN_ID);

  const { container } = render(
    <div data-testid="host">
      <p>host text</p>
    </div>,
  );

  return {
    container,
    host: screen.getByTestId("host"),
    /** Calls a browser function the way a plugin does, through the sandbox. */
    call: <T,>(native: object, thisArg: unknown, ...args: unknown[]): T => {
      // the sandbox returns an object, which is callable when it gets a function
      const distorted = distort(native) as (...args: unknown[]) => T;
      return distorted.apply(thisArg, args);
    },
    distort,
  };
}

describe("custom visualization sandbox nodes off the page", () => {
  it("gives the plugin an empty replacement for a host node that was removed from the page", () => {
    const { container, host, distort } = setup();
    const paragraph = screen.getByText("host text");

    // eslint-disable-next-line testing-library/no-container -- the host's own element
    container.remove();

    for (const node of [host, paragraph]) {
      const seen = distort(node);
      expect(seen).not.toBe(node);
      expect(seen).toBeEmptyDOMElement();
    }
  });

  it("blocks Range.surroundContents on a range over the host's markup", () => {
    const { call, host } = setup();
    const element = call<HTMLElement>(
      Document.prototype.createElement,
      document,
      "div",
    );
    const range = document.createRange();
    range.selectNodeContents(host);

    expect(() =>
      call(Range.prototype.surroundContents, range, element),
    ).toThrow("blocked Range.surroundContents outside the plugin");
    expect(host).toHaveTextContent("host text");
    expect(element).toBeEmptyDOMElement();
  });

  it("gives the plugin only empty replacements from Range.extractContents over the host's markup", () => {
    const { call, distort, host } = setup();
    const paragraph = screen.getByText("host text");
    const range = document.createRange();
    range.selectNodeContents(host);

    const extracted = call<DocumentFragment>(
      Range.prototype.extractContents,
      range,
    );

    expect(extracted).toHaveTextContent("host text");
    for (const node of [extracted, paragraph]) {
      const seen = distort(node);
      expect(seen).not.toBe(node);
      expect(seen).toHaveProperty("textContent", "");
    }
  });

  it("gives the plugin an empty document for a clone of the host document", () => {
    const { call, distort } = setup();

    const cloned = call<Document>(Node.prototype.cloneNode, document, true);
    // the raw clone still holds the host page
    expect(cloned.querySelector('[data-testid="host"]')).not.toBeNull();

    // but the plugin only receives it through the membrane
    const seen = distort(cloned) as Document;
    expect(seen).not.toBe(cloned);
    expect(seen.querySelector('[data-testid="host"]')).toBeNull();
    expect(seen.body?.textContent ?? "").toBe("");
  });

  it("blocks Range.toString over the host's markup", () => {
    const { call, host } = setup();
    const range = document.createRange();
    range.selectNodeContents(host);

    expect(() => call(Range.prototype.toString, range)).toThrow(
      "blocked Range.toString outside the plugin",
    );
  });

  it("still reads a Range over the plugin's own content", () => {
    const { call } = setup();
    const element = call<HTMLElement>(
      Document.prototype.createElement,
      document,
      "div",
    );
    element.textContent = "chart";
    const range = document.createRange();
    range.selectNodeContents(element);

    expect(call<string>(Range.prototype.toString, range)).toBe("chart");
  });
});
