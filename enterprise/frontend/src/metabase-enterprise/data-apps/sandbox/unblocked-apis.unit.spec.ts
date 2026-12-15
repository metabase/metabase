import { makeSandboxDistortionCallback } from "metabase/utils/scripts-sandbox";

import { makeDistortionCallback } from "./distortions";
import type { SandboxBlockedListener } from "./types";

const BLOCKED_CLICK_MESSAGE =
  "[data-app sales] blocked API call: HTMLElement.click";

function setup() {
  const onBlocked = jest.fn<
    ReturnType<SandboxBlockedListener>,
    Parameters<SandboxBlockedListener>
  >();
  const callback = makeDistortionCallback("sales", window, [], onBlocked);

  // The membrane types a distortion as `object -> object`, erasing the call
  // signature of the native ref it replaces, so restore it to invoke it.
  const distort = <T extends object>(ref: T) => callback(ref) as T;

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
      const onClick = jest.fn();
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
      const onClick = jest.fn();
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

    it("checks a file input by its real type, not by what the app sets on it", () => {
      const { click } = setup();
      render(`<input id="target" type="file" />`);
      const input = byId("target");
      Object.defineProperty(input, "type", { value: "text" });
      Object.defineProperty(input, "closest", { value: () => null });
      Object.setPrototypeOf(input, HTMLButtonElement.prototype);

      expect(() => click.call(input)).toThrow(BLOCKED_CLICK_MESSAGE);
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
});
