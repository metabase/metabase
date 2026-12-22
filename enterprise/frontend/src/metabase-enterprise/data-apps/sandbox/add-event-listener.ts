import { coerceToString } from "metabase/utils/scripts-sandbox/coerce";
import { getter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";
import {
  ADD_EVENT_LISTENER,
  GLOBAL_BLOCKED_EVENT_TYPES,
} from "metabase/utils/scripts-sandbox/distortions-event";

// UI libraries such as Radix use these for Escape, arrow keys and IME input.
export const APP_DOCUMENT_EVENT_TYPES = new Set([
  "keydown",
  "keyup",
  "compositionstart",
  "compositionupdate",
  "compositionend",
]);

const NODE_TYPE_GETTER = getter(Node.prototype, "nodeType");

export function isWindow(value: object): boolean {
  try {
    const ownWindow: unknown = Reflect.get(value, "window");

    return ownWindow === value;
  } catch {
    return false;
  }
}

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
  realm: Window;
  shared: (value: object) => object;
  reportBlocked: (message: string) => void;
  errorPrefix: string;
};

export function makeAddEventListenerDistortion(
  value: object,
  { realm, shared, reportBlocked, errorPrefix }: AddEventListenerDistortionOpts,
): AddEventListener | null {
  if (value !== ADD_EVENT_LISTENER) {
    return null;
  }

  // The membrane types a distortion as `object -> object`.
  const sharedAddEventListener = shared(value) as AddEventListener;
  const appDocument = realm.document;

  return function addEventListener(
    this: EventTarget,
    type: string,
    listener: EventListenerOrEventListenerObject | null,
    options?: boolean | AddEventListenerOptions,
  ) {
    const eventType = coerceToString(type);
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
