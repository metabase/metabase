import { GLOBAL_BLOCKED_EVENT_TYPES } from "metabase/utils/scripts-sandbox/distortions-event";

import { APP_DOCUMENT_EVENT_TYPES } from "./add-event-listener";
import { makeDistortionCallback } from "./distortions";
import type { SandboxBlockedListener } from "./types";

type AddEventListener = typeof EventTarget.prototype.addEventListener;

const STILL_BLOCKED_EVENT_TYPES = [...GLOBAL_BLOCKED_EVENT_TYPES].filter(
  (type) => !APP_DOCUMENT_EVENT_TYPES.has(type),
);

type SetupOpts = {
  realm?: Window & typeof globalThis;
};

function setup({ realm = window }: SetupOpts = {}) {
  const onBlocked = jest.fn<
    ReturnType<SandboxBlockedListener>,
    Parameters<SandboxBlockedListener>
  >();
  const callback = makeDistortionCallback("sales", realm, [], onBlocked);
  // The membrane types a distortion as `object -> object`, erasing the call
  // signature of the native ref it replaces, so restore it to invoke it.
  const addEventListener = callback(
    EventTarget.prototype.addEventListener,
  ) as AddEventListener;

  return { addEventListener, onBlocked };
}

function appendFrame() {
  const frame = document.createElement("iframe");
  document.body.appendChild(frame);

  const frameWindow = frame.contentWindow;
  const frameDocument = frame.contentDocument;

  if (!frameWindow || !frameDocument) {
    throw new Error("Expected the frame to have a window and a document");
  }

  // A jsdom frame's window carries the full set of globals, as a browser's does.
  const frameRealm = frameWindow as Window & typeof globalThis;

  // Except `fetch`, which jsdom lacks and the test setup adds to the top window
  // only. The sandbox wraps the window's `fetch`, so give the frame one.
  frameRealm.fetch = window.fetch;

  return { frame, frameRealm, frameDocument };
}

describe("data-app addEventListener distortion", () => {
  const appTargets = [
    { name: "document", target: document },
    { name: "window", target: window },
  ];

  describe.each(appTargets)("on the app's own $name", ({ target }) => {
    it.each([...APP_DOCUMENT_EVENT_TYPES])(
      "lets the app listen for %s",
      (type) => {
        const { addEventListener, onBlocked } = setup();
        const listener = jest.fn();

        addEventListener.call(target, type, listener);
        target.dispatchEvent(new Event(type));

        expect(listener).toHaveBeenCalledTimes(1);
        expect(onBlocked).not.toHaveBeenCalled();

        target.removeEventListener(type, listener);
        target.dispatchEvent(new Event(type));

        expect(listener).toHaveBeenCalledTimes(1);
      },
    );

    it.each(STILL_BLOCKED_EVENT_TYPES)(
      "still blocks a listener for %s",
      (type) => {
        const { addEventListener, onBlocked } = setup();
        const message = `[data-app sales] blocked addEventListener for global event type: ${type}`;

        expect(() => addEventListener.call(target, type, () => {})).toThrow(
          message,
        );
        expect(onBlocked).toHaveBeenCalledWith({ type: "api", message });
      },
    );
  });

  it("registers the event type the check saw", () => {
    const { addEventListener } = setup();
    const listener = jest.fn();

    let reads = 0;
    const type = { toString: () => (reads++ === 0 ? "keydown" : "paste") };

    // A type whose string changes between reads must not pass the check as
    // `keydown` and register as `paste`.
    addEventListener.call(document, type as unknown as string, listener);

    document.dispatchEvent(new Event("paste"));
    expect(listener).not.toHaveBeenCalled();

    document.dispatchEvent(new Event("keydown"));
    expect(listener).toHaveBeenCalledTimes(1);

    document.removeEventListener("keydown", listener);
  });

  it("blocks key listeners on an ancestor's document and window", () => {
    const { frame, frameRealm, frameDocument } = appendFrame();
    const { addEventListener, onBlocked } = setup({ realm: frameRealm });

    // The app's own document is the frame's.
    expect(() =>
      addEventListener.call(frameDocument, "keydown", () => {}),
    ).not.toThrow();

    expect(() => addEventListener.call(document, "keydown", () => {})).toThrow(
      "[data-app sales] blocked addEventListener for global event type: keydown",
    );
    expect(() =>
      addEventListener.call(window, "compositionstart", () => {}),
    ).toThrow(
      "[data-app sales] blocked addEventListener for global event type: compositionstart",
    );
    expect(onBlocked).toHaveBeenCalledTimes(2);

    frame.remove();
  });

  it("blocks key listeners on a frame's document and window that aren't the app's", () => {
    const { frame, frameRealm, frameDocument } = appendFrame();
    const { addEventListener } = setup();

    expect(() =>
      addEventListener.call(frameDocument, "keydown", () => {}),
    ).toThrow(
      "[data-app sales] blocked addEventListener for global event type: keydown",
    );
    expect(() => addEventListener.call(frameRealm, "keyup", () => {})).toThrow(
      "[data-app sales] blocked addEventListener for global event type: keyup",
    );

    frame.remove();
  });

  it("keeps allowing every event type on the app's elements", () => {
    const { addEventListener } = setup();
    const element = document.createElement("div");
    const listener = jest.fn();

    addEventListener.call(element, "paste", listener);
    element.dispatchEvent(new Event("paste"));

    expect(listener).toHaveBeenCalledTimes(1);
  });
});
