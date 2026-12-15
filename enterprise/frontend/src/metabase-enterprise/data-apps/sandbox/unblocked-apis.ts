type NativeGetter = (this: unknown) => unknown;

const nativeGetter = (proto: object, key: string): NativeGetter | undefined =>
  Object.getOwnPropertyDescriptor(proto, key)?.get;

const nativeSetter = (proto: object, key: string): unknown =>
  Object.getOwnPropertyDescriptor(proto, key)?.set;

/**
 * Native APIs the shared sandbox blocks that a data app may call as they are:
 *   - `requestSubmit()` fires the form's `submit` event, as pressing Enter in
 *     the form does. CSP `form-action` still decides where a form may go, and
 *     `submit()`, which skips the event, stays blocked.
 *   - Constructed stylesheets load nothing a `<style>` element can't, and a
 *     data app may already create `<style>`. React Resizable Panels sets its
 *     resize cursor with one.
 *   - The `navigator.clipboard` getter lets an app copy text, which its iframe
 *     already allows with `clipboard-write`. Reading stays blocked by the
 *     shared `Clipboard.read` and `Clipboard.readText` blocks.
 */
const UNBLOCKED_NATIVE_REFS = new Set<unknown>(
  [
    HTMLFormElement.prototype.requestSubmit,
    nativeGetter(Document.prototype, "adoptedStyleSheets"),
    nativeSetter(Document.prototype, "adoptedStyleSheets"),
    nativeGetter(ShadowRoot.prototype, "adoptedStyleSheets"),
    nativeSetter(ShadowRoot.prototype, "adoptedStyleSheets"),
    CSSStyleSheet.prototype.replace,
    CSSStyleSheet.prototype.replaceSync,
    nativeGetter(Navigator.prototype, "clipboard"),
  ].filter(Boolean),
);

const CLICK = HTMLElement.prototype.click;

// Captured once and called on the element, so the guest can't swap them. The
// native getters check the element's real interface, which the guest can't
// fake with its own properties or another prototype.
const CLOSEST: (this: unknown, selectors: string) => unknown =
  Element.prototype.closest;
const GET_ROOT_NODE: NativeGetter = Node.prototype.getRootNode;
const SHADOW_ROOT_HOST = nativeGetter(ShadowRoot.prototype, "host");
const LABEL_CONTROL = nativeGetter(HTMLLabelElement.prototype, "control");
const INPUT_TYPE = nativeGetter(HTMLInputElement.prototype, "type");

// Undefined when `target` doesn't have the native API, such as the `control`
// of an element that isn't a label.
const callNative = (fn: NativeGetter | undefined, target: unknown): unknown => {
  try {
    return fn?.call(target);
  } catch {
    return undefined;
  }
};

const closest = (node: unknown, selectors: string): unknown => {
  try {
    return CLOSEST.call(node, selectors);
  } catch {
    return null;
  }
};

const isFileInputOrItsLabel = (inputOrLabel: unknown) => {
  const control = callNative(LABEL_CONTROL, inputOrLabel) ?? inputOrLabel;

  return callNative(INPUT_TYPE, control) === "file";
};

// A click follows a link around the element, or opens the file picker of an
// input or label around it. It bubbles out of a shadow root to its host, so
// the walk goes on around each host.
function opensLinkOrFilePicker(element: HTMLElement): boolean {
  let node: unknown = element;

  while (node) {
    const isInLink = closest(node, "a, area") != null;
    const inputOrLabel = closest(node, "input, label");

    if (isInLink || isFileInputOrItsLabel(inputOrLabel)) {
      return true;
    }

    node = callNative(SHADOW_ROOT_HOST, callNative(GET_ROOT_NODE, node));
  }

  return false;
}

type UnblockedApiDistortionOpts = {
  /** Reports a blocked call, as the shared distortion does. */
  reportBlocked: (message: string) => void;
  errorPrefix: string;
};

/**
 * Data-app distortion for native APIs the shared sandbox blocks. Headless UI
 * libraries, such as Radix and Base UI under shadcn/ui, call them from their
 * keyboard handlers: a menu item chosen with Enter, a radio moved with the
 * arrow keys. Returns the API itself for [[UNBLOCKED_NATIVE_REFS]], and a
 * `click()` that still refuses to follow a link or open a file picker.
 * Returns null for everything else, which goes to the shared distortion.
 */
export function makeUnblockedApiDistortion(
  value: object,
  { reportBlocked, errorPrefix }: UnblockedApiDistortionOpts,
): object | null {
  if (UNBLOCKED_NATIVE_REFS.has(value)) {
    return value;
  }

  if (value !== CLICK) {
    return null;
  }

  return function click(this: HTMLElement) {
    if (opensLinkOrFilePicker(this)) {
      const message = `[${errorPrefix}] blocked API call: HTMLElement.click`;

      reportBlocked(message);
      throw new Error(message);
    }

    return CLICK.call(this);
  };
}
