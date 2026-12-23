import { ADD_EVENT_LISTENER } from "metabase/utils/scripts-sandbox/distortions-event";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = 1;

// `document` stands in for `window`: both are blocked the same way, and the
// Jest `window` is not a valid EventTarget across realms.
function setup() {
  const distorted = makeDistortionCallback(PLUGIN_ID)(ADD_EVENT_LISTENER);
  // the sandbox types a distortion as `object`; it keeps the function's signature
  return distorted as typeof ADD_EVENT_LISTENER;
}

describe("custom visualization sandbox message events", () => {
  it("blocks a message listener on the document", () => {
    const addEventListener = setup();

    expect(() => addEventListener.call(document, "message", jest.fn())).toThrow(
      "[plugin 1] blocked addEventListener for global event type: message",
    );
  });

  // guard: other events on the document, and message on the plugin's own elements, stay allowed
  it("allows a click listener on the document and a message listener on the plugin's own element", () => {
    const addEventListener = setup();
    const onClick = jest.fn();
    const onMessage = jest.fn();
    const element = document.createElement("div");

    addEventListener.call(document, "click", onClick);
    addEventListener.call(element, "message", onMessage);
    document.dispatchEvent(new Event("click"));
    element.dispatchEvent(new Event("message"));
    document.removeEventListener("click", onClick);

    expect(onClick).toHaveBeenCalledTimes(1);
    expect(onMessage).toHaveBeenCalledTimes(1);
  });
});
