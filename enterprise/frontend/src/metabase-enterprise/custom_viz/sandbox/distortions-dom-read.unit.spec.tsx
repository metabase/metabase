import { render, screen } from "__support__/ui";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = 7;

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

  // guard: charts build elements this way, so they must keep working
  it("gives the plugin the nodes it made, and what is inside of them, as they are", () => {
    const { call, distort } = setup();

    const element = call<HTMLElement>(
      Document.prototype.createElement,
      document,
      "div",
    );
    element.innerHTML = "<b>bold</b>";
    const bold = element.children[0];
    const svg = call<SVGSVGElement>(
      Document.prototype.createElementNS,
      document,
      "http://www.w3.org/2000/svg",
      "svg",
    );
    const text = call<Text>(Document.prototype.createTextNode, document, "t");
    const clone = call<Node>(Node.prototype.cloneNode, element, true);

    for (const node of [element, bold, svg, text, clone]) {
      expect(distort(node)).toBe(node);
    }
  });

  it("gives the plugin the audio element and the CDATA section it made, as they are", () => {
    const { call, distort } = setup();
    const xmlDocument = document.implementation.createDocument(null, "xml");

    // the sandbox returns an object, which is a constructor when it gets one
    const PluginAudio = distort(Audio) as typeof Audio;
    const audio = new PluginAudio();
    const section = call<CDATASection>(
      Document.prototype.createCDATASection,
      xmlDocument,
      "a < b",
    );

    expect(distort(audio)).toBe(audio);
    expect(distort(section)).toBe(section);
  });

  it("gives the plugin its custom element, and an empty replacement for the host's element with the same tag", () => {
    const { distort, host } = setup();
    const shadowRoot = host.attachShadow({ mode: "open" });
    shadowRoot.innerHTML = "<x-kpi>host text</x-kpi>";
    const hostElement = shadowRoot.children[0];
    const constructed = jest.fn();
    // the sandbox returns an object, which is a constructor when it gets one
    const PluginHTMLElement = distort(HTMLElement) as typeof HTMLElement;
    class Kpi extends PluginHTMLElement {
      constructor() {
        super();
        constructed(this);
      }
    }
    customElements.define("x-kpi", Kpi);

    const element = new Kpi();

    expect(distort(element)).toBe(element);
    expect(distort(hostElement)).toBeEmptyDOMElement();
    // the replacement must not run the plugin's class again
    expect(constructed.mock.calls).toEqual([[hostElement], [element]]);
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
});
