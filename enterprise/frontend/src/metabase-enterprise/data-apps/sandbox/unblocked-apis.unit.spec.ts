import { makeSandboxDistortionCallback } from "metabase/utils/scripts-sandbox";
import { setter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";

import type { makeDistortionCallback } from "./distortions";
import { setupDistortion } from "./test-utils";
import type { SandboxBlockedListener } from "./types";

const BLOCKED_CLICK_MESSAGE =
  "[data-app sales] blocked API call: HTMLElement.click";

function setup() {
  const { distort, onBlocked } = setupDistortion();

  return {
    click: distort(HTMLElement.prototype.click),
    requestSubmit: distort(HTMLFormElement.prototype.requestSubmit),
    submit: distort(HTMLFormElement.prototype.submit),
    onBlocked,
  };
}

function render(html: string) {
  document.body.innerHTML = html;
}

type StandIn = (this: unknown, ...args: unknown[]) => unknown;

class StandInClipboard extends EventTarget {
  read() {
    return Promise.resolve();
  }

  readText() {
    return Promise.resolve();
  }

  writeText() {
    return Promise.resolve();
  }

  get onclipboardchange() {
    return null;
  }

  set onclipboardchange(_handler: unknown) {}
}

const getClipboard: StandIn = () => new StandInClipboard();
const getDocumentSheets: StandIn = () => [];
const setDocumentSheets: StandIn = () => undefined;
const getShadowRootSheets: StandIn = () => [];
const setShadowRootSheets: StandIn = () => undefined;
const replace: StandIn = () => Promise.resolve();
const replaceSync: StandIn = () => undefined;

const STYLESHEET_REFS = [
  { name: "Document.get adoptedStyleSheets", ref: getDocumentSheets },
  { name: "Document.set adoptedStyleSheets", ref: setDocumentSheets },
  { name: "ShadowRoot.get adoptedStyleSheets", ref: getShadowRootSheets },
  { name: "ShadowRoot.set adoptedStyleSheets", ref: setShadowRootSheets },
  { name: "CSSStyleSheet.replace", ref: replace },
  { name: "CSSStyleSheet.replaceSync", ref: replaceSync },
];

// Returns a function that restores what `target[key]` was before.
function defineStandIn(
  target: object,
  key: string,
  descriptor: PropertyDescriptor,
): () => void {
  const original = Object.getOwnPropertyDescriptor(target, key);
  Object.defineProperty(target, key, { configurable: true, ...descriptor });

  return () => {
    if (original) {
      Object.defineProperty(target, key, original);
    } else {
      Reflect.deleteProperty(target, key);
    }
  };
}

function byId(id: string): HTMLElement {
  const element = document.getElementById(id);

  if (!element) {
    throw new Error(`Expected #${id} to be rendered`);
  }

  return element;
}

describe("data-app unblocked APIs", () => {
  afterEach(() => {
    document.body.innerHTML = "";
  });

  describe("click()", () => {
    it("lets the app click a button", () => {
      const { click, onBlocked } = setup();
      render(`<button id="target">Save</button>`);
      const onClick = jest.fn<void, [Event]>();
      byId("target").addEventListener("click", onClick);

      click.call(byId("target"));

      expect(onClick).toHaveBeenCalledTimes(1);
      expect(onBlocked).not.toHaveBeenCalled();
    });

    it("lets the app click a radio and a checkbox's label", () => {
      const { click } = setup();
      render(`
        <input id="radio" type="radio" name="size" />
        <input id="checkbox" type="checkbox" />
        <label id="label" for="checkbox">Remember</label>
      `);

      click.call(byId("radio"));
      click.call(byId("label"));

      expect(byId("radio")).toBeChecked();
      expect(byId("checkbox")).toBeChecked();
    });

    it.each([
      {
        name: "a link",
        html: `<a id="target" href="#next">Next</a>`,
        watched: "target",
      },
      {
        name: "an element inside a link",
        html: `<a id="link" href="#next"><span id="target">Next</span></a>`,
        watched: "link",
      },
      {
        name: "a file input",
        html: `<input id="target" type="file" />`,
        watched: "target",
      },
      {
        name: "a label for a file input",
        html: `<input id="file" type="file" /><label id="target" for="file">Upload</label>`,
        watched: "file",
      },
      {
        name: "an element inside a label around a file input",
        html: `<label><span id="target">Upload</span><input id="file" type="file" /></label>`,
        watched: "file",
      },
    ])("still blocks clicking $name", ({ html, watched }) => {
      const { click, onBlocked } = setup();
      render(html);
      const onClick = jest.fn<void, [Event]>();
      byId(watched).addEventListener("click", onClick);

      expect(() => click.call(byId("target"))).toThrow(BLOCKED_CLICK_MESSAGE);
      expect(onBlocked).toHaveBeenCalledWith({
        type: "api",
        message: BLOCKED_CLICK_MESSAGE,
      });
      expect(onClick).not.toHaveBeenCalled();
    });

    it("still blocks clicking inside a shadow root whose host is in a link", () => {
      const { click } = setup();
      render(`<a id="link" href="#next"><span id="host"></span></a>`);
      const button = document.createElement("button");
      byId("host").attachShadow({ mode: "open" }).appendChild(button);

      expect(() => click.call(button)).toThrow(BLOCKED_CLICK_MESSAGE);
    });

    it("still blocks clicking an element slotted into a link in a shadow root", () => {
      const { click, onBlocked } = setup();
      render(`<span id="host"><span id="target">Next</span></span>`);
      const link = document.createElement("a");
      link.href = "#next";
      link.appendChild(document.createElement("slot"));
      byId("host").attachShadow({ mode: "open" }).appendChild(link);
      const onClick = jest.fn<void, [Event]>();
      link.addEventListener("click", onClick);

      expect(() => click.call(byId("target"))).toThrow(BLOCKED_CLICK_MESSAGE);
      expect(onBlocked).toHaveBeenCalledWith({
        type: "api",
        message: BLOCKED_CLICK_MESSAGE,
      });
      expect(onClick).not.toHaveBeenCalled();
    });

    it.each([
      {
        name: "a checkbox inside a link",
        html: `<a href="#next"><input id="target" type="checkbox" /></a>`,
      },
      {
        name: "an element inside an anchor without an href",
        html: `<a><span id="target">Next</span></a>`,
      },
      {
        name: "a button inside a label around a file input",
        html: `<label><input type="file" /><button id="target" type="button">Upload</button></label>`,
      },
    ])(
      "lets the app click $name, which follows no link and opens no file picker",
      ({ html }) => {
        const { click, onBlocked } = setup();
        render(html);
        const onClick = jest.fn<void, [Event]>();
        byId("target").addEventListener("click", onClick);

        click.call(byId("target"));

        expect(onClick).toHaveBeenCalledTimes(1);
        expect(onBlocked).not.toHaveBeenCalled();
      },
    );

    it("checks a file input by its real type, not by what the app sets on it", () => {
      const { click } = setup();
      render(`<input id="target" type="file" />`);
      const input = byId("target");
      Object.defineProperty(input, "type", { value: "text" });
      Object.defineProperty(input, "closest", { value: () => null });
      Object.setPrototypeOf(input, HTMLButtonElement.prototype);

      expect(() => click.call(input)).toThrow(BLOCKED_CLICK_MESSAGE);
    });

    it("keeps click() blocked for custom visualizations", () => {
      const customViz = makeSandboxDistortionCallback("plugin 1");
      const click = customViz(HTMLElement.prototype.click);
      render(`<button id="target">Save</button>`);
      const onClick = jest.fn<void, [Event]>();
      byId("target").addEventListener("click", onClick);

      expect(() => click.call(byId("target"))).toThrow(
        "[plugin 1] blocked API call: HTMLElement.click",
      );
      expect(onClick).not.toHaveBeenCalled();
    });
  });

  describe("forms", () => {
    it("lets the app submit a form through its submit event", () => {
      const { requestSubmit } = setup();
      render(`<form id="form"><input name="q" /></form>`);
      const form = byId("form");
      const onSubmit = jest.fn((event: Event) => event.preventDefault());
      form.addEventListener("submit", onSubmit);

      requestSubmit.call(form);

      expect(onSubmit).toHaveBeenCalledTimes(1);
    });

    it("keeps requestSubmit() blocked for custom visualizations", () => {
      const customViz = makeSandboxDistortionCallback("plugin 1");
      const requestSubmit = customViz(HTMLFormElement.prototype.requestSubmit);
      render(`<form id="form"></form>`);

      expect(() => requestSubmit.call(byId("form"))).toThrow(
        "[plugin 1] blocked API call: HTMLFormElement.requestSubmit",
      );
    });

    it("still blocks submit(), which skips the submit event", () => {
      const { submit } = setup();
      render(`<form id="form"></form>`);

      expect(() => submit.call(byId("form"))).toThrow(
        "[data-app sales] blocked API call: HTMLFormElement.submit",
      );
    });
  });

  // jsdom has no `Clipboard`, `navigator.clipboard` getter, `adoptedStyleSheets`
  // or `CSSStyleSheet.replace`, and the sandbox modules capture these refs when
  // they load, so these tests define stand-ins first and load fresh modules.
  // The callbacks are built while the fresh modules are in the registry: Jest
  // loads a module's package imports, such as `metabase/utils/scripts-sandbox`,
  // on first use.
  describe("clipboard and constructed stylesheets", () => {
    let restoreStandIns: Array<() => void> = [];
    let dataApp: ReturnType<typeof makeDistortionCallback>;
    let customViz: ReturnType<typeof makeSandboxDistortionCallback>;
    const onBlocked = jest.fn<
      ReturnType<SandboxBlockedListener>,
      Parameters<SandboxBlockedListener>
    >();

    // See `setupDistortion` for why the distorted ref is cast back to its type.
    const distort = <T extends object>(ref: T) => dataApp(ref) as T;

    beforeAll(async () => {
      restoreStandIns = [
        defineStandIn(window, "Clipboard", { value: StandInClipboard }),
        defineStandIn(Navigator.prototype, "clipboard", {
          get: getClipboard,
        }),
        defineStandIn(Document.prototype, "adoptedStyleSheets", {
          get: getDocumentSheets,
          set: setDocumentSheets,
        }),
        defineStandIn(ShadowRoot.prototype, "adoptedStyleSheets", {
          get: getShadowRootSheets,
          set: setShadowRootSheets,
        }),
        defineStandIn(CSSStyleSheet.prototype, "replace", { value: replace }),
        defineStandIn(CSSStyleSheet.prototype, "replaceSync", {
          value: replaceSync,
        }),
      ];

      await jest.isolateModulesAsync(async () => {
        const distortions = await import("./distortions");
        const scriptsSandbox = await import("metabase/utils/scripts-sandbox");

        dataApp = distortions.makeDistortionCallback(
          "sales",
          window,
          [],
          onBlocked,
        );
        customViz = scriptsSandbox.makeSandboxDistortionCallback("plugin 1");
      });
    });

    beforeEach(() => {
      onBlocked.mockClear();
    });

    afterAll(() => {
      restoreStandIns.forEach((restore) => restore());
    });

    it("lets the app get navigator.clipboard to copy", () => {
      expect(distort(getClipboard)).toBe(getClipboard);
    });

    it.each(["read", "readText"] as const)(
      "still blocks reading the clipboard with Clipboard.%s",
      (key) => {
        const message = `[data-app sales] blocked API call: Clipboard.${key}`;
        const read = distort(StandInClipboard.prototype[key]);

        expect(() => read.call(new StandInClipboard())).toThrow(message);
        expect(onBlocked).toHaveBeenCalledWith({ type: "api", message });
        expect(distort(StandInClipboard.prototype.writeText)).toBe(
          StandInClipboard.prototype.writeText,
        );
      },
    );

    it("still blocks Clipboard.onclipboardchange", () => {
      const message =
        "[data-app sales] blocked API call: Clipboard.set onclipboardchange";
      const setOnClipboardChange = setter(
        StandInClipboard.prototype,
        "onclipboardchange",
      );

      if (!setOnClipboardChange) {
        throw new Error("Expected the stand-in to have the setter");
      }

      const distorted = distort(setOnClipboardChange);

      expect(() => distorted.call(new StandInClipboard(), () => {})).toThrow(
        message,
      );
      expect(onBlocked).toHaveBeenCalledWith({ type: "api", message });
    });

    it.each(STYLESHEET_REFS)("lets the app use $name", ({ ref }) => {
      expect(distort(ref)).toBe(ref);
    });

    it("keeps the navigator.clipboard getter blocked for custom visualizations", () => {
      expect(() => customViz(getClipboard).call(navigator)).toThrow(
        "[plugin 1] blocked API call: Navigator.get clipboard",
      );
    });

    it.each(STYLESHEET_REFS)(
      "keeps $name blocked for custom visualizations",
      ({ name, ref }) => {
        expect(() => customViz(ref).call(document)).toThrow(
          `[plugin 1] blocked API call: ${name}`,
        );
      },
    );
  });
});
