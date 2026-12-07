import { getSaveDomImageStyles, waitForStylesheets } from "./image-exports";

const parseSelectors = (css: string) => {
  const style = document.createElement("style");
  style.textContent = css;
  document.head.appendChild(style);
  const selectors = Array.from(style.sheet?.cssRules ?? []).map((rule) =>
    rule instanceof CSSStyleRule ? rule.selectorText : rule.cssText,
  );
  style.remove();
  return selectors;
};

describe("getSaveDomImageStyles", () => {
  it("emits flat rules that parse without CSS nesting support", () => {
    expect(parseSelectors(getSaveDomImageStyles(false))).toEqual([
      ".saving-dom-image .saving-dom-image-hidden",
      ".saving-dom-image .saving-dom-image-display-none",
      ".saving-dom-image .saving-dom-image-overflow-visible",
      expect.stringMatching(/^\.saving-dom-image \[data-dashcard-key\]/),
    ]);
  });

  it("prefixes every rule with the scope, including the text overflow rule", () => {
    const selectors = parseSelectors(
      getSaveDomImageStyles(true, ".mb-wrapper"),
    );

    expect(selectors).toHaveLength(5);
    expect(selectors).toEqual(
      selectors.map(() =>
        expect.stringMatching(/^\.mb-wrapper \.saving-dom-image /),
      ),
    );
  });
});

describe("waitForStylesheets", () => {
  const createDocument = (linkCount: number) => {
    const doc = document.implementation.createHTMLDocument();
    const links = Array.from({ length: linkCount }, () => {
      const link = doc.createElement("link");
      link.rel = "stylesheet";
      doc.head.appendChild(link);
      return link;
    });
    return { doc, links };
  };

  const isSettled = async (promise: Promise<void>) => {
    let settled = false;
    promise.then(() => (settled = true));
    await Promise.resolve();
    await Promise.resolve();
    return settled;
  };

  afterEach(() => {
    jest.useRealTimers();
  });

  it("resolves at once when no stylesheet is loading", async () => {
    const { doc } = createDocument(0);

    await expect(waitForStylesheets(doc)).resolves.toBeUndefined();
  });

  it("waits until every stylesheet has loaded or failed", async () => {
    const { doc, links } = createDocument(2);
    const promise = waitForStylesheets(doc);

    links[0].dispatchEvent(new Event("load"));
    expect(await isSettled(promise)).toBe(false);

    links[1].dispatchEvent(new Event("error"));
    await expect(promise).resolves.toBeUndefined();
  });

  it("gives up on a stylesheet that never loads", async () => {
    jest.useFakeTimers();
    const { doc } = createDocument(1);
    const promise = waitForStylesheets(doc);
    expect(await isSettled(promise)).toBe(false);

    jest.advanceTimersByTime(5000);

    await expect(promise).resolves.toBeUndefined();
  });
});
