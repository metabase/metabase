import { coerceToString } from "metabase/utils/scripts-sandbox/coerce";
import { getter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";
import {
  ADD_EVENT_LISTENER,
  GLOBAL_BLOCKED_EVENT_TYPES,
} from "metabase/utils/scripts-sandbox/distortions-event";

/**
 * Event types a data app may listen for on its own `document` and `window`.
 * Headless UI libraries, such as Radix and Base UI under shadcn/ui, listen for
 * them there to close an overlay on Escape, move through a menu with the arrow
 * keys, and keep a popover open while someone types with an IME. Every other
 * type in the shared blocklist, such as `paste`, `input` and `storage`, stays
 * blocked.
 */
export const APP_DOCUMENT_EVENT_TYPES = new Set([
  "keydown",
  "keyup",
  "compositionstart",
  "compositionupdate",
  "compositionend",
]);

// `navigator.clipboard` fires it when anything is copied, including in
// Metabase's page, so a listener would learn when someone copies there.
const CLIPBOARD_CHANGE_EVENT_TYPE = "clipboardchange";

const NODE_TYPE_GETTER = getter(Node.prototype, "nodeType");

/**
 * Whether `value`'s `window` property is itself, as a window's is. The guest
 * can give its own object such a property, and that object is then treated as
 * a window.
 */
export function isWindow(value: object): boolean {
  try {
    const ownWindow: unknown = Reflect.get(value, "window");

    return ownWindow === value;
  } catch {
    return false;
  }
}

// A document answers the native `nodeType` getter with `DOCUMENT_NODE`, which
// the guest can't fake.
function isDocumentOrWindow(target: unknown): boolean {
  if (typeof target !== "object" || target === null) {
    return false;
  }

  if (isWindow(target)) {
    return true;
  }

  try {
    return NODE_TYPE_GETTER?.call(target) === Node.DOCUMENT_NODE;
  } catch {
    return false;
  }
}

type AddEventListener = typeof ADD_EVENT_LISTENER;

type AddEventListenerDistortionOpts = {
  /** The data app's own window, whose document is the app's iframe document. */
  realm: Window;
  /** The shared sandbox distortion this one falls back to. */
  shared: (value: object) => object;
  /** Reports a blocked call, as the shared distortion does. */
  reportBlocked: (message: string) => void;
  errorPrefix: string;
};

/**
 * Data-app `addEventListener` distortion, or null when `value` isn't
 * `addEventListener`. On the app's own `document` and `window`, it lets a
 * guest listen for [[APP_DOCUMENT_EVENT_TYPES]]. On any other document or
 * window, such as Metabase's page around the app, it blocks every type in the
 * shared blocklist. It blocks `clipboardchange` listeners on every target.
 * Everything else goes to the shared distortion.
 */
export function makeAddEventListenerDistortion(
  value: object,
  { realm, shared, reportBlocked, errorPrefix }: AddEventListenerDistortionOpts,
): AddEventListener | null {
  if (value !== ADD_EVENT_LISTENER) {
    return null;
  }

  // A distortion callback is typed `object -> object` (the membrane erases the
  // call signature), so restore the signature of the ref it stands in for.
  const sharedAddEventListener = shared(value) as AddEventListener;
  const appDocument = realm.document;

  return function addEventListener(
    this: EventTarget,
    type: string,
    listener: EventListenerOrEventListenerObject | null,
    options?: boolean | AddEventListenerOptions,
  ) {
    // Read once, so the check and the registration see the same type.
    const eventType = coerceToString(type);

    if (eventType === CLIPBOARD_CHANGE_EVENT_TYPE) {
      const message = `[${errorPrefix}] blocked addEventListener for event type: ${eventType}`;

      reportBlocked(message);
      throw new Error(message);
    }

    const isAppDocumentOrWindow = this === appDocument || this === realm;

    if (isAppDocumentOrWindow && APP_DOCUMENT_EVENT_TYPES.has(eventType)) {
      return ADD_EVENT_LISTENER.call(this, eventType, listener, options);
    }

    const isOtherDocumentOrWindow =
      !isAppDocumentOrWindow && isDocumentOrWindow(this);

    if (
      isOtherDocumentOrWindow &&
      GLOBAL_BLOCKED_EVENT_TYPES.has(eventType.toLowerCase())
    ) {
      const message = `[${errorPrefix}] blocked addEventListener for global event type: ${eventType}`;

      reportBlocked(message);
      throw new Error(message);
    }

    return sharedAddEventListener.call(this, eventType, listener, options);
  };
}
