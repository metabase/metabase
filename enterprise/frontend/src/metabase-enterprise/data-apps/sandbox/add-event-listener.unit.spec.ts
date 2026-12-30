import { getter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";

import { APP_DOCUMENT_EVENT_TYPES } from "./add-event-listener";
import { setupDistortion } from "./test-utils";

const STILL_BLOCKED_EVENT_TYPES = [
  "keypress",
  "beforeinput",
  "input",
  "paste",
  "copy",
  "cut",
  "beforepaste",
  "beforecopy",
  "beforecut",
  "storage",
];

// Under the node:test runner, `window` is Node's global object with jsdom's
// members copied onto it, and jsdom refuses it as the `this` of a native
// method. The document's own window is jsdom's under both runners.
function documentWindow() {
  const view: unknown = getter(Document.prototype, "defaultView")?.call(
    document,
  );

  if (!(view instanceof Window)) {
    throw new Error("Expected the document to have a window");
  }

  // A jsdom window carries the full set of globals.
  return view as Window & typeof globalThis;
}

const topWindow = documentWindow();

type SetupOpts = {
  realm?: Window & typeof globalThis;
};

function setup({ realm = topWindow }: SetupOpts = {}) {
  const { distort, onBlocked } = setupDistortion({ realm });

  return {
    addEventListener: distort(EventTarget.prototype.addEventListener),
    onBlocked,
  };
}

function appendFrame() {
  const frame = document.createElement("iframe");
  document.body.appendChild(frame);

  const frameWindow = frame.contentWindow;
  const frameDocument = frame.contentDocument;

  if (!frameWindow || !frameDocument) {
    throw new Error("Expected the frame to have a window and a document");
  }

  // A jsdom frame's window carries the full set of globals.
  const frameRealm = frameWindow as Window & typeof globalThis;

  // jsdom lacks `fetch`, and the test setup adds it to the top window only.
  frameRealm.fetch = window.fetch;

  return { frame, frameRealm, frameDocument };
}

describe("data-app addEventListener distortion", () => {
  const appTargets = [
    { name: "document", target: document },
    { name: "window", target: topWindow },
  ];

  describe.each(appTargets)("on the app's own $name", ({ target }) => {
    it.each([...APP_DOCUMENT_EVENT_TYPES])(
      "lets the app listen for %s",
      (type) => {
        const { addEventListener, onBlocked } = setup();
        const listener = jest.fn<void, [Event]>();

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
        const listener = jest.fn<void, [Event]>();
        const message = `[data-app sales] blocked addEventListener for global event type: ${type}`;

        expect(() => addEventListener.call(target, type, listener)).toThrow(
          message,
        );
        expect(onBlocked).toHaveBeenCalledWith({ type: "api", message });

        target.dispatchEvent(new Event(type));
        expect(listener).not.toHaveBeenCalled();
      },
    );
  });

  it("registers the event type the check saw", () => {
    const { addEventListener } = setup();
    const listener = jest.fn<void, [Event]>();

    let reads = 0;
    const type = { toString: () => (reads++ === 0 ? "keydown" : "paste") };

    Reflect.apply(addEventListener, document, [type, listener]);

    document.dispatchEvent(new Event("paste"));
    expect(listener).not.toHaveBeenCalled();

    document.dispatchEvent(new Event("keydown"));
    expect(listener).toHaveBeenCalledTimes(1);

    document.removeEventListener("keydown", listener);
  });

  it("blocks key listeners on an ancestor's document and window", () => {
    const { frame, frameRealm, frameDocument } = appendFrame();
    const { addEventListener, onBlocked } = setup({ realm: frameRealm });
    const listener = jest.fn<void, [Event]>();

    expect(() =>
      addEventListener.call(frameDocument, "keydown", () => {}),
    ).not.toThrow();

    expect(() => addEventListener.call(document, "keydown", listener)).toThrow(
      "[data-app sales] blocked addEventListener for global event type: keydown",
    );
    expect(() =>
      addEventListener.call(topWindow, "compositionstart", listener),
    ).toThrow(
      "[data-app sales] blocked addEventListener for global event type: compositionstart",
    );
    expect(onBlocked).toHaveBeenCalledTimes(2);

    frame.remove();
  });

  it("blocks key listeners on a frame's document and window that aren't the app's", () => {
    const { frame, frameRealm, frameDocument } = appendFrame();
    const { addEventListener } = setup();
    const listener = jest.fn<void, [Event]>();

    expect(() =>
      addEventListener.call(frameDocument, "keydown", listener),
    ).toThrow(
      "[data-app sales] blocked addEventListener for global event type: keydown",
    );
    expect(() => addEventListener.call(frameRealm, "keyup", listener)).toThrow(
      "[data-app sales] blocked addEventListener for global event type: keyup",
    );

    frameDocument.dispatchEvent(new Event("keydown"));
    frameRealm.dispatchEvent(new Event("keyup"));
    expect(listener).not.toHaveBeenCalled();

    frame.remove();
  });

  it("keeps allowing a blocklisted event type on the app's elements", () => {
    const { addEventListener } = setup();
    const element = document.createElement("div");
    const listener = jest.fn<void, [Event]>();

    addEventListener.call(element, "paste", listener);
    element.dispatchEvent(new Event("paste"));

    expect(listener).toHaveBeenCalledTimes(1);
  });
});
