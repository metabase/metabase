import { ADD_EVENT_LISTENER } from "metabase/utils/scripts-sandbox/distortions-event";
import type { CustomVizPluginId } from "metabase-types/api";

import { makeDistortionCallback } from "./distortions";

// a test plugin id
const PLUGIN_ID = 1 as CustomVizPluginId;

// `document` stands in for `window` as the global target: both are blocked the
// same way (`isGlobalEventTarget`), and the jest harness's `window` is not a
// cross-realm-valid EventTarget, so the sibling tests assert on `document` too.
function distortedAddEventListener() {
  const distort = makeDistortionCallback(PLUGIN_ID);
  const distorted = distort(ADD_EVENT_LISTENER);
  if (typeof distorted !== "function") {
    throw new Error("expected a distorted addEventListener function");
  }
  // the membrane types a distortion as `object`; it keeps addEventListener's signature
  return distorted as typeof ADD_EVENT_LISTENER;
}

describe("custom-viz sandbox blocks window message events", () => {
  it("blocks addEventListener for message on a global target", () => {
    const addEventListener = distortedAddEventListener();

    expect(() => addEventListener.call(document, "message", () => {})).toThrow(
      /blocked addEventListener for global event type: message/,
    );
  });

  it("still blocks the shared keylogger event types", () => {
    const addEventListener = distortedAddEventListener();

    expect(() => addEventListener.call(document, "keydown", () => {})).toThrow(
      /keydown/,
    );
  });

  it("allows an ordinary event and a message listener on a non-global target", () => {
    const addEventListener = distortedAddEventListener();
    const onClick = jest.fn();

    addEventListener.call(document, "click", onClick);
    document.dispatchEvent(new Event("click"));
    expect(onClick).toHaveBeenCalledTimes(1);
    document.removeEventListener("click", onClick);

    const element = document.createElement("div");
    expect(() =>
      addEventListener.call(element, "message", jest.fn()),
    ).not.toThrow();
  });

  it("blocks assigning the onmessage handler property", () => {
    const distort = makeDistortionCallback(PLUGIN_ID);
    const setter =
      Object.getOwnPropertyDescriptor(window, "onmessage")?.set ??
      Object.getOwnPropertyDescriptor(Window.prototype, "onmessage")?.set;
    if (!setter) {
      throw new Error("expected a window.onmessage setter");
    }

    const distorted = distort(setter);
    expect(distorted).not.toBe(setter);
    // the distortion keeps the setter call shape and throws for any assignment
    const blockedSetter = distorted as (value: unknown) => void;
    expect(() => blockedSetter.call(document, jest.fn())).toThrow(/onmessage/);
  });
});
