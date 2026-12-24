import { MessageChannel } from "node:worker_threads";

import { waitFor } from "__support__/ui";
import { ADD_EVENT_LISTENER } from "metabase/utils/scripts-sandbox/distortions-event";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = 1;

// `message` on the document is blocked. The window has its own messages, tested
// below.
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

describe("custom visualization sandbox window messages", () => {
  const openChannels: MessageChannel[] = [];

  beforeAll(() => {
    // jsdom has no MessageChannel
    class TestMessageChannel extends MessageChannel {
      constructor() {
        super();
        openChannels.push(this);
      }
    }
    Object.assign(globalThis, { MessageChannel: TestMessageChannel });
  });

  afterEach(() => {
    // an open channel keeps the test process alive
    openChannels.splice(0).forEach(({ port1 }) => port1.close());
  });

  function setupWindow() {
    const distort = makeDistortionCallback(PLUGIN_ID);
    const call = (native: unknown, ...args: unknown[]): unknown => {
      // the sandbox types a distortion as `object`; it is callable for a function
      const distorted = distort(native as object) as typeof Function.prototype;
      return Reflect.apply(distorted, window, args);
    };
    const onmessage = Object.getOwnPropertyDescriptor(window, "onmessage");

    return {
      addListener: (listener: EventListener) =>
        call(ADD_EVENT_LISTENER, "message", listener),
      removeListener: (listener: EventListener) =>
        call(EventTarget.prototype.removeEventListener, "message", listener),
      setOnMessage: (handler: EventListener) => call(onmessage?.set, handler),
      getOnMessage: () => call(onmessage?.get),
      postMessage: (data: unknown) => call(window.postMessage, data, "*"),
    };
  }

  it("gives the plugin the messages that it posts to its own window", async () => {
    const plugin = setupWindow();
    const listener = jest.fn();
    const removedListener = jest.fn();
    const handler = jest.fn();
    plugin.addListener(listener);
    plugin.addListener(removedListener);
    plugin.removeListener(removedListener);
    plugin.setOnMessage(handler);

    plugin.postMessage("from the plugin");
    expect(listener).not.toHaveBeenCalled();

    await waitFor(() => expect(handler).toHaveBeenCalledTimes(1));
    expect(plugin.getOnMessage()).toBe(handler);
    expect(listener).toHaveBeenCalledTimes(1);
    expect(listener).toHaveBeenCalledWith(
      expect.objectContaining({ data: "from the plugin", source: window }),
    );
    expect(removedListener).not.toHaveBeenCalled();
  });

  it("never gives the plugin a message that the page receives", async () => {
    const plugin = setupWindow();
    const received: unknown[] = [];
    const record = (event: Event) =>
      received.push(event instanceof MessageEvent && event.data);
    const pageListener = jest.fn();
    window.addEventListener("message", pageListener);
    plugin.addListener(record);
    plugin.setOnMessage(record);

    window.dispatchEvent(new MessageEvent("message", { data: "page" }));
    plugin.postMessage("plugin");

    await waitFor(() => expect(received).toHaveLength(2));
    window.removeEventListener("message", pageListener);
    expect(received).toEqual(["plugin", "plugin"]);
    expect(pageListener).toHaveBeenCalledTimes(1);
  });
});
