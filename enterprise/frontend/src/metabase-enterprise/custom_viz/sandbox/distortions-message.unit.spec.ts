import { MessageChannel } from "node:worker_threads";

import { waitFor } from "__support__/ui";
import { getNextId } from "__support__/utils";
import { ADD_EVENT_LISTENER } from "metabase/utils/scripts-sandbox/distortions-event";

import { makeDistortionCallback } from "./distortions";

const PLUGIN_ID = getNextId();

function setup() {
  const distort = makeDistortionCallback(PLUGIN_ID);

  /** Calls a browser function the way a plugin does, through the sandbox. */
  const call = (native: unknown, thisArg: unknown, ...args: unknown[]) => {
    // the sandbox types a distortion as `object`; it is callable for a function
    const distorted = distort(native as object) as typeof Function.prototype;
    return Reflect.apply(distorted, thisArg, args);
  };
  const setOnMessage = (owner: object, target: object, handler: unknown) =>
    call(
      Object.getOwnPropertyDescriptor(owner, "onmessage")?.set,
      target,
      handler,
    );

  return { call, setOnMessage };
}

type Plugin = ReturnType<typeof setup>;

describe("custom visualization sandbox message events", () => {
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

  it("blocks a message listener on the document", () => {
    const { call } = setup();

    expect(() =>
      call(ADD_EVENT_LISTENER, document, "message", jest.fn()),
    ).toThrow(
      "[plugin 1] blocked addEventListener for global event type: message",
    );
  });

  it.each([
    {
      name: "window.addEventListener",
      listen: ({ call }: Plugin, listener: EventListener) =>
        call(ADD_EVENT_LISTENER, window, "message", listener),
    },
    {
      name: "window.onmessage",
      listen: ({ setOnMessage }: Plugin, listener: EventListener) =>
        setOnMessage(window, window, listener),
    },
    {
      name: "document.body.onmessage",
      listen: ({ setOnMessage }: Plugin, listener: EventListener) =>
        setOnMessage(HTMLBodyElement.prototype, document.body, listener),
    },
  ])(
    "gives the plugin only the messages it posts itself, never the page's, through $name",
    async ({ listen }) => {
      const plugin = setup();
      const received: unknown[] = [];
      const pageListener = jest.fn();
      window.addEventListener("message", pageListener);
      listen(plugin, (event) =>
        received.push(event instanceof MessageEvent && event.data),
      );

      window.dispatchEvent(new MessageEvent("message", { data: "page" }));
      plugin.call(window.postMessage, window, "plugin", "*");

      await waitFor(() => expect(received).toContain("plugin"));
      window.removeEventListener("message", pageListener);
      expect(received).toEqual(["plugin"]);
      expect(pageListener).toHaveBeenCalledTimes(1);
    },
  );
});
