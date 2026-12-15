import {
  type NativeGetter,
  getter,
  setter,
} from "metabase/utils/scripts-sandbox/distortions-blocked-apis";

/**
 * Native APIs the shared sandbox blocks that a data app may call as they are:
 *   - `requestSubmit()` fires the form's `submit` event, as pressing Enter in
 *     the form does. CSP `form-action` still decides where a form may go, and
 *     `submit()`, which skips the event, stays blocked.
 *   - Constructed stylesheets load nothing a `<style>` element can't, and a
 *     data app may already create `<style>`. React Resizable Panels sets its
 *     resize cursor with a constructed stylesheet.
 *   - The `navigator.clipboard` getter lets an app copy text, which its iframe
 *     already allows with `clipboard-write`. Reading the clipboard and
 *     `onclipboardchange` stay blocked by the shared blocklist, and
 *     `clipboardchange` listeners by `makeAddEventListenerDistortion`.
 */
const UNBLOCKED_NATIVE_REFS = new Set<unknown>(
  [
    HTMLFormElement.prototype.requestSubmit,
    getter(Document.prototype, "adoptedStyleSheets"),
    setter(Document.prototype, "adoptedStyleSheets"),
    getter(ShadowRoot.prototype, "adoptedStyleSheets"),
    setter(ShadowRoot.prototype, "adoptedStyleSheets"),
    CSSStyleSheet.prototype.replace,
    CSSStyleSheet.prototype.replaceSync,
    getter(Navigator.prototype, "clipboard"),
  ].filter(Boolean),
);

const CLICK = HTMLElement.prototype.click;

// Captured once and called on the element, so the guest can't swap them. The
// native functions read the element's own state, which the guest can't fake
// with its own properties or another prototype.
const HAS_ATTRIBUTE: (this: unknown, name: string) => unknown =
  Element.prototype.hasAttribute;
const LOCAL_NAME = getter(Element.prototype, "localName");
const ASSIGNED_SLOT = getter(Element.prototype, "assignedSlot");
const PARENT_NODE = getter(Node.prototype, "parentNode");
const SHADOW_ROOT_HOST = getter(ShadowRoot.prototype, "host");
const LABEL_CONTROL = getter(HTMLLabelElement.prototype, "control");
const INPUT_TYPE = getter(HTMLInputElement.prototype, "type");

const callNative = (fn: NativeGetter | undefined, target: unknown): unknown => {
  try {
    return fn?.call(target);
  } catch {
    return undefined;
  }
};

const hasHref = (link: unknown): boolean => {
  try {
    return !!HAS_ATTRIBUTE.call(link, "href");
  } catch {
    return false;
  }
};

// The next node on a click's event path: the slot an element is slotted into,
// else its parent, and out of a shadow root to its host.
const nextOnEventPath = (node: unknown): unknown => {
  const slot = callNative(ASSIGNED_SLOT, node);

  if (slot) {
    return slot;
  }

  const parent = callNative(PARENT_NODE, node);

  return callNative(SHADOW_ROOT_HOST, parent) ?? parent;
};

const isFileInputLabel = (label: unknown) =>
  callNative(INPUT_TYPE, callNative(LABEL_CONTROL, label)) === "file";

// Walks the click's event path to the element whose default action the click
// runs. A checkbox or radio inside a link toggles and follows no link, and a
// label does nothing for a click on a control inside it.
function opensLinkOrFilePicker(element: HTMLElement): boolean {
  let node: unknown = element;
  let isInsideControl = false;

  while (node) {
    const name = callNative(LOCAL_NAME, node);

    if ((name === "a" || name === "area") && hasHref(node)) {
      return true;
    }

    if (name === "input") {
      const type = callNative(INPUT_TYPE, node);

      if (type === "file") {
        return true;
      }

      if (type === "checkbox" || type === "radio") {
        return false;
      }
    }

    if (name === "label" && !isInsideControl && isFileInputLabel(node)) {
      return true;
    }

    if (
      name === "button" ||
      name === "input" ||
      name === "select" ||
      name === "textarea"
    ) {
      isInsideControl = true;
    }

    node = nextOnEventPath(node);
  }

  return false;
}

/** The shared sandbox distortion callback, as the membrane types it. */
type SharedDistortion = (value: object) => object;

/**
 * Data-app distortion for some native APIs that the shared sandbox blocks.
 * Returns the API itself for [[UNBLOCKED_NATIVE_REFS]], and for `click()` a
 * wrapper that refuses a click that would follow a link or open a file picker.
 * That keeps a library's `click()` from doing either by accident. It isn't a
 * boundary: a dispatched click event or `showPicker()` does both. Returns null
 * for every other value. Headless UI libraries, such as Radix and Base UI under
 * shadcn/ui, call `click()` and `requestSubmit()` from their keyboard handlers:
 * a menu item chosen with Enter, a radio moved with the arrow keys.
 */
export function makeUnblockedApiDistortion(
  value: object,
  shared: SharedDistortion,
): object | null {
  if (UNBLOCKED_NATIVE_REFS.has(value)) {
    return value;
  }

  if (value !== CLICK) {
    return null;
  }

  // A distortion callback is typed `object -> object` (the membrane erases the
  // call signature), so restore the signature of the ref it stands in for.
  const sharedClick = shared(value) as typeof CLICK;

  return function click(this: HTMLElement) {
    if (opensLinkOrFilePicker(this)) {
      // Throws and reports the block, as for a custom visualization.
      return sharedClick.call(this);
    }

    return CLICK.call(this);
  };
}
