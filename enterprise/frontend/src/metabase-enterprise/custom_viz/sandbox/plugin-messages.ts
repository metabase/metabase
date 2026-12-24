import { coerceToString } from "metabase/utils/scripts-sandbox/coerce";
import {
  getter,
  setter,
} from "metabase/utils/scripts-sandbox/distortions-blocked-apis";

const POST_MESSAGE = window.postMessage;
const REMOVE_EVENT_LISTENER = EventTarget.prototype.removeEventListener;

// `onmessage` on a body or frameset element is the handler of the window
const ON_MESSAGE_OWNERS = [
  window,
  Window.prototype,
  HTMLBodyElement.prototype,
  HTMLFrameSetElement.prototype,
];
const ON_MESSAGE_GETTERS = new Set<unknown>(
  ON_MESSAGE_OWNERS.map((owner) => getter(owner, "onmessage")).filter(Boolean),
);
const ON_MESSAGE_SETTERS = new Set<unknown>(
  ON_MESSAGE_OWNERS.map((owner) => setter(owner, "onmessage")).filter(Boolean),
);

/**
 * Stands in for the `message` events of the window. Common libraries post
 * messages to their own window to run code later. The plugin gets the messages
 * that it posts itself, and never the ones that the host page receives.
 */
export class PluginMessages {
  private readonly target = new EventTarget();
  private channel: MessageChannel | null = null;
  private onmessage: EventListener | null = null;

  constructor() {
    // one listener for the handler, as the same function can also be a listener
    this.target.addEventListener("message", (event) =>
      this.onmessage?.call(window, event),
    );
  }

  addListener(
    listener: EventListenerOrEventListenerObject | null,
    options?: boolean | AddEventListenerOptions,
  ) {
    this.target.addEventListener("message", listener, options);
  }

  /**
   * Returns the function that the plugin gets instead of `native`, or
   * `undefined` when `native` has nothing to do with messages of the window.
   */
  distort(native: object): object | undefined {
    if (native === POST_MESSAGE) {
      return this.distortPostMessage();
    }
    if (native === REMOVE_EVENT_LISTENER) {
      return this.distortRemoveEventListener();
    }
    if (ON_MESSAGE_GETTERS.has(native)) {
      return () => this.onmessage;
    }
    if (ON_MESSAGE_SETTERS.has(native)) {
      return (handler: unknown) => {
        this.onmessage = isEventListener(handler) ? handler : null;
      };
    }
    return undefined;
  }

  private distortPostMessage() {
    const post = (message: unknown, transfer: Transferable[]) => {
      this.channel ??= this.createChannel();
      this.channel.port2.postMessage(message, transfer);
    };

    return function postMessage(this: Window | undefined, ...args: unknown[]) {
      const target = this ?? window;
      if (target !== window) {
        Reflect.apply(POST_MESSAGE, target, args);
        return;
      }
      const [message, targetOrOptions, transfer] =
        // the browser's own function takes the same arguments
        args as [
          unknown,
          (string | WindowPostMessageOptions)?,
          Transferable[]?,
        ];
      const options =
        typeof targetOrOptions === "object" ? targetOrOptions : undefined;
      post(message, transfer ?? options?.transfer ?? []);
    };
  }

  private distortRemoveEventListener() {
    const messageTarget = this.target;

    return function removeEventListener(
      this: EventTarget | undefined,
      type: string,
      listener: EventListenerOrEventListenerObject | null,
      options?: boolean | EventListenerOptions,
    ) {
      const target = this ?? window;
      const eventType = coerceToString(type);
      const isWindowMessage = target === window && eventType === "message";
      REMOVE_EVENT_LISTENER.call(
        isWindowMessage ? messageTarget : target,
        eventType,
        listener,
        options,
      );
    };
  }

  // Like `postMessage` of the window, a channel copies the data and delivers it
  // later.
  private createChannel() {
    const channel = new MessageChannel();
    channel.port1.onmessage = ({ data, ports }: MessageEvent<unknown>) => {
      this.target.dispatchEvent(
        new MessageEvent("message", {
          data,
          ports: [...ports],
          source: window,
          origin: window.origin,
        }),
      );
    };
    return channel;
  }
}

function isEventListener(value: unknown): value is EventListener {
  return typeof value === "function";
}
