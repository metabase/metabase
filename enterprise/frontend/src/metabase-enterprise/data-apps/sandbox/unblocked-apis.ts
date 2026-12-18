import {
  type NativeGetter,
  getter,
  setter,
} from "metabase/utils/scripts-sandbox/distortions-blocked-apis";

// React Resizable Panels sets its resize cursor with a constructed stylesheet.
const UNBLOCKED_NATIVE_REFS = new Set<unknown>(
  [
    HTMLFormElement.prototype.requestSubmit,
    getter(Document.prototype, "adoptedStyleSheets"),
    setter(Document.prototype, "adoptedStyleSheets"),
    getter(ShadowRoot.prototype, "adoptedStyleSheets"),
    setter(ShadowRoot.prototype, "adoptedStyleSheets"),
    CSSStyleSheet.prototype.replace,
    CSSStyleSheet.prototype.replaceSync,
  ].filter(Boolean),
);

const CLICK = HTMLElement.prototype.click;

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

// A checkbox or radio inside a link toggles and follows no link, and a label
// does nothing for a click on a control inside it.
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

type SharedDistortion = (value: object) => object;

// Headless UI libraries, such as Radix and Base UI under shadcn/ui, call
// `click()` and `requestSubmit()` from their keyboard handlers.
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

  // The membrane types a distortion as `object -> object`.
  const sharedClick = shared(value) as typeof CLICK;

  return function click(this: HTMLElement) {
    if (opensLinkOrFilePicker(this)) {
      return sharedClick.call(this);
    }

    return CLICK.call(this);
  };
}
