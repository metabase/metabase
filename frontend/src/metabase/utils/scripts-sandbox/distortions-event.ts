import { coerceToString } from "./coerce";

export const ADD_EVENT_LISTENER = EventTarget.prototype.addEventListener;

// Event types that, when listened for on `document` or `window`, let the
// sandboxed script read what is typed or copied anywhere in that document,
// outside its own subtree. Listening on script-owned elements still works,
// and that's where the script's own UI events live. A data app owns its whole
// document, so its sandbox allows the key and composition types there.
export const GLOBAL_BLOCKED_EVENT_TYPES = new Set([
  "keydown",
  "keyup",
  "keypress",
  "beforeinput",
  "input",
  "paste",
  "copy",
  "cut",
  "beforepaste",
  "beforecopy",
  "beforecut",
  "compositionstart",
  "compositionupdate",
  "compositionend",
  "storage",
]);

function isGlobalEventTarget(target: unknown): boolean {
  return target instanceof Document || target instanceof Window;
}

export function addEventListenerDistortion(errorPrefix: string) {
  return function addEventListener(
    this: EventTarget,
    type: string,
    listener: EventListenerOrEventListenerObject | null,
    options?: boolean | AddEventListenerOptions,
  ): void {
    const eventType = coerceToString(type);
    if (
      isGlobalEventTarget(this) &&
      GLOBAL_BLOCKED_EVENT_TYPES.has(eventType.toLowerCase())
    ) {
      throw new Error(
        `[${errorPrefix}] blocked addEventListener for global event type: ${eventType}`,
      );
    }
    return ADD_EVENT_LISTENER.call(this, eventType, listener, options);
  };
}
