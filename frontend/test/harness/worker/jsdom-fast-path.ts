// Fast paths for jsdom internals that dominate React Testing Library specs:
// O(1) label-control and #id querySelector lookup, lazy Element.style
// allocation, per-window invalid-selector caching, on-demand CSSOM parsing of
// Mantine CSS-variable/breakpoint sheets, and lazy per-property getComputedStyle.
import { createRequire } from "node:module";

import type * as Jsdom from "jsdom";

type NodeImpl = {
  nodeType: number;
  _localName?: string;
  parentNode: NodeImpl | null;
  _ownerDocument: DocumentImpl;
  _globalObject: object;
  isConnected?: boolean;
  getAttributeNS(namespace: string | null, name: string): string | null;
  hasAttributeNS(namespace: string | null, name: string): boolean;
  getRootNode(options: Record<string, unknown>): RootImpl;
};

type HTMLCollectionImpl = {
  readonly length: number;
  item(index: number): NodeImpl | null;
};

type RootImpl = NodeImpl & {
  _ids?: Record<string, NodeImpl[] | undefined>;
  getElementById?(id: string): NodeImpl | null;
  getElementsByTagName?(name: string): HTMLCollectionImpl;
};

type DocumentImpl = RootImpl & {
  _defaultView?: object | null;
  _styleSheets?: StyleSheetListImpl;
  readonly styleSheets: StyleSheetListImpl;
  querySelector(selectors: string): NodeImpl | null;
};

type CssStyleLike = ArrayLike<string> & {
  getPropertyValue(property: string): string;
};

type CssRuleLike = {
  readonly selectorText?: string;
  readonly style?: CssStyleLike;
  readonly media?: ArrayLike<string>;
  readonly cssRules?: ArrayLike<CssRuleLike>;
};

type StyleSheetLike = {
  readonly cssRules?: ArrayLike<CssRuleLike>;
};

type StyleSheetListImpl = {
  readonly length: number;
  item(index: number): StyleSheetLike | null;
};

type LabelImpl = NodeImpl & {
  readonly control: NodeImpl | null;
};

type LabelableImpl = NodeImpl & {
  _labels?: unknown;
};

type StyleElementImpl = NodeImpl & {
  sheet: StyleSheetLike | null;
  _updateAStyleBlock(): void;
};

type ElementImpl = NodeImpl & {
  matches(selectors: string): boolean;
};

type InlineStyleLike = {
  readonly display?: string;
  readonly visibility?: string;
  readonly pointerEvents?: string;
  getPropertyValue(property: string): string;
};

type SelectorElementImpl = NodeImpl & {
  _ownerDocument: DocumentImpl;
  _lazyStyle?: InlineStyleLike | null;
};

type InlineStyleMixinImpl = NodeImpl & {
  _settingCssText: boolean;
  _lazyStyle: CSSStyleDeclaration | null;
  _initElementCSSInlineStyle(): void;
  setAttributeNS(namespace: string | null, name: string, value: string): void;
  readonly _style: CSSStyleDeclaration;
};

type IndexedRule = {
  selector: string;
  requiredClass: string | null;
  isSimpleClass: boolean;
  value: string;
};

type SheetRuleIndex = {
  ruleCount: number;
  byProperty: Map<string, IndexedRule[]>;
};

type TagDependentProp = {
  cssProp: string;
  sheetProps: readonly string[];
  styledTags: Set<string>;
  bodyDefault?: string;
};

type ComputedStyleContext = {
  docImpl: DocumentImpl | null;
  elt: Element;
  eltImpl: SelectorElementImpl | null;
  inlineStyle: InlineStyleLike | undefined;
  getFull: () => CSSStyleDeclaration;
};

const jsdomRequire = createRequire(
  createRequire(import.meta.url).resolve("jest-environment-jsdom"),
);

const idlUtils: {
  implForWrapper(wrapper: unknown): unknown;
} = jsdomRequire("jsdom/lib/jsdom/living/generated/utils.js");

const selectorsHelper: {
  matchesDontThrow(elImpl: SelectorElementImpl, selector: string): boolean;
} = jsdomRequire("jsdom/lib/jsdom/living/helpers/selectors.js");

const {
  domSymbolTree,
}: {
  domSymbolTree: { treeIterator(root: NodeImpl): Iterable<NodeImpl> };
} = jsdomRequire("jsdom/lib/jsdom/living/helpers/internal-constants.js");

const formControls: {
  isLabelable(node: NodeImpl): boolean;
  getLabelsForLabelable(node: LabelableImpl): unknown;
} = jsdomRequire("jsdom/lib/jsdom/living/helpers/form-controls.js");

const deferredStylesByDoc = new WeakMap<object, Set<StyleElementImpl>>();
const sheetRuleIndexes = new WeakMap<object, SheetRuleIndex>();
let originalUpdateStyleBlock: ((this: StyleElementImpl) => void) | null = null;
let helpersInstalled = false;
let prototypesInstalled = false;

// Matches jsdom 26's default-stylesheet.js display rules verbatim.
const NONE_DISPLAY_TAGS = new Set([
  "HEAD",
  "META",
  "TITLE",
  "LINK",
  "STYLE",
  "SCRIPT",
  "DATALIST",
  "PARAM",
  "NOFRAMES",
  "TEMPLATE",
]);

// HTML is omitted because rrweb-cssom merges @namespace into rule 0's
// selectorText, so stock jsdom 26 leaves documentElement.display as "".
const BLOCK_DISPLAY_TAGS = new Set([
  "BODY",
  "P",
  "DIV",
  "LAYER",
  "ARTICLE",
  "ASIDE",
  "FOOTER",
  "HEADER",
  "HGROUP",
  "MAIN",
  "NAV",
  "SECTION",
  "ADDRESS",
  "BLOCKQUOTE",
  "FIGCAPTION",
  "FIGURE",
  "CENTER",
  "HR",
  "H1",
  "H2",
  "H3",
  "H4",
  "H5",
  "H6",
  "UL",
  "MENU",
  "DIR",
  "OL",
  "DD",
  "DL",
  "DT",
  "FORM",
  "LEGEND",
  "FIELDSET",
  "OPTGROUP",
  "OPTION",
  "PRE",
  "XMP",
  "PLAINTEXT",
  "LISTING",
  "FRAMESET",
  "FRAME",
  "DETAILS",
  "SUMMARY",
]);

const SPECIAL_DISPLAY_TAGS = new Map<string, string>([
  ["LI", "list-item"],
  ["Q", "inline"],
  ["MAP", "inline"],
  ["AREA", "inline"],
  ["OUTPUT", "inline"],
  ["TABLE", "table"],
  ["THEAD", "table-header-group"],
  ["TBODY", "table-row-group"],
  ["TFOOT", "table-footer-group"],
  ["COL", "table-column"],
  ["COLGROUP", "table-column-group"],
  ["TR", "table-row"],
  ["TD", "table-cell"],
  ["TH", "table-cell"],
  ["CAPTION", "table-caption"],
  ["TEXTAREA", "inline-block"],
  ["SELECT", "inline-block"],
  ["BUTTON", "inline-block"],
  ["MARQUEE", "inline-block"],
  ["METER", "inline-block"],
  ["PROGRESS", "inline-block"],
]);

// Properties absent from jsdom 26's default stylesheet and resolved-value list
// that always return "" on both property access and getPropertyValue().
const EMPTY_STRING_JS_TO_CSS = new Map<string, string>([
  ["opacity", "opacity"],
  ["content", "content"],
  ["overflow", "overflow"],
  ["overflowX", "overflow-x"],
  ["overflowY", "overflow-y"],
  ["transform", "transform"],
  ["transformOrigin", "transform-origin"],
  ["perspective", "perspective"],
  ["contain", "contain"],
  ["filter", "filter"],
  ["willChange", "will-change"],
  ["containerType", "container-type"],
  ["direction", "direction"],
  ["writingMode", "writing-mode"],
  ["top", "top"],
  ["bottom", "bottom"],
  ["translate", "translate"],
  ["scale", "scale"],
  ["rotate", "rotate"],
  ["scrollbarGutter", "scrollbar-gutter"],
]);

const EMPTY_STRING_CSS_PROPS = new Set(EMPTY_STRING_JS_TO_CSS.values());

// Box-model and positioning properties read hot by @floating-ui/dom,
// FloatingIndicator and react-remove-scroll-bar, paired with the tags that
// jsdom's default stylesheet styles so non-empty UA defaults delegate to jsdom.
const SIZE_STYLED_TAGS = new Set(["METER", "PROGRESS", "DIALOG", "INPUT"]);
const MARGIN_STYLED_TAGS = new Set([
  "BODY",
  "DIALOG",
  "INPUT",
  "TEXTAREA",
  "SELECT",
  "BUTTON",
  "PRE",
  "XMP",
  "PLAINTEXT",
  "LISTING",
  "FORM",
]);
const PADDING_STYLED_TAGS = new Set([
  "DIALOG",
  "INPUT",
  "BUTTON",
  "TEXTAREA",
  "OPTION",
]);
const BORDER_WIDTH_STYLED_TAGS = new Set([
  "FIELDSET",
  "HR",
  "INPUT",
  "BUTTON",
  "SELECT",
  "TEXTAREA",
  "IFRAME",
  "DIALOG",
  "LEGEND",
]);

const TAG_DEPENDENT_BY_JS = new Map<string, TagDependentProp>([
  [
    "position",
    {
      cssProp: "position",
      sheetProps: ["position"],
      styledTags: new Set(["DIALOG"]),
    },
  ],
  [
    "left",
    {
      cssProp: "left",
      sheetProps: ["left"],
      styledTags: new Set(["DIALOG"]),
    },
  ],
  [
    "right",
    {
      cssProp: "right",
      sheetProps: ["right"],
      styledTags: new Set(["DIALOG"]),
    },
  ],
  [
    "width",
    {
      cssProp: "width",
      sheetProps: ["width"],
      styledTags: SIZE_STYLED_TAGS,
    },
  ],
  [
    "height",
    {
      cssProp: "height",
      sheetProps: ["height"],
      styledTags: SIZE_STYLED_TAGS,
    },
  ],
  [
    "marginTop",
    {
      cssProp: "margin-top",
      sheetProps: ["margin-top", "margin"],
      styledTags: MARGIN_STYLED_TAGS,
      bodyDefault: "8px",
    },
  ],
  [
    "marginRight",
    {
      cssProp: "margin-right",
      sheetProps: ["margin-right", "margin"],
      styledTags: MARGIN_STYLED_TAGS,
      bodyDefault: "8px",
    },
  ],
  [
    "marginBottom",
    {
      cssProp: "margin-bottom",
      sheetProps: ["margin-bottom", "margin"],
      styledTags: MARGIN_STYLED_TAGS,
      bodyDefault: "8px",
    },
  ],
  [
    "marginLeft",
    {
      cssProp: "margin-left",
      sheetProps: ["margin-left", "margin"],
      styledTags: MARGIN_STYLED_TAGS,
      bodyDefault: "8px",
    },
  ],
  [
    "paddingTop",
    {
      cssProp: "padding-top",
      sheetProps: ["padding-top", "padding"],
      styledTags: PADDING_STYLED_TAGS,
    },
  ],
  [
    "paddingRight",
    {
      cssProp: "padding-right",
      sheetProps: ["padding-right", "padding"],
      styledTags: PADDING_STYLED_TAGS,
    },
  ],
  [
    "paddingBottom",
    {
      cssProp: "padding-bottom",
      sheetProps: ["padding-bottom", "padding"],
      styledTags: PADDING_STYLED_TAGS,
    },
  ],
  [
    "paddingLeft",
    {
      cssProp: "padding-left",
      sheetProps: ["padding-left", "padding"],
      styledTags: PADDING_STYLED_TAGS,
    },
  ],
  [
    "borderTopWidth",
    {
      cssProp: "border-top-width",
      sheetProps: ["border-top-width", "border-width", "border-top", "border"],
      styledTags: BORDER_WIDTH_STYLED_TAGS,
    },
  ],
  [
    "borderRightWidth",
    {
      cssProp: "border-right-width",
      sheetProps: [
        "border-right-width",
        "border-width",
        "border-right",
        "border",
      ],
      styledTags: BORDER_WIDTH_STYLED_TAGS,
    },
  ],
  [
    "borderBottomWidth",
    {
      cssProp: "border-bottom-width",
      sheetProps: [
        "border-bottom-width",
        "border-width",
        "border-bottom",
        "border",
      ],
      styledTags: BORDER_WIDTH_STYLED_TAGS,
    },
  ],
  [
    "borderLeftWidth",
    {
      cssProp: "border-left-width",
      sheetProps: [
        "border-left-width",
        "border-width",
        "border-left",
        "border",
      ],
      styledTags: BORDER_WIDTH_STYLED_TAGS,
    },
  ],
]);

const TAG_DEPENDENT_BY_CSS = new Map<string, TagDependentProp>(
  Array.from(TAG_DEPENDENT_BY_JS.values(), (entry) => [entry.cssProp, entry]),
);

// Properties that jsdom 26 leaves undefined on direct property access and ""
// on getPropertyValue().
const UNDEFINED_PROP_JS_NAMES = new Set(["backdropFilter", "zoom"]);
const UNDEFINED_PROP_CSS_PROPS = new Set(["backdrop-filter", "zoom"]);

const DEFERRED_MANTINE_STYLE_VALUES = new Set(["", "true", "classes"]);
const CSS_WIDE_KEYWORDS = new Set(["unset", "inherit", "initial"]);
const SIMPLE_CLASS_SELECTOR = /^\.([A-Za-z0-9_-]+)$/;
const TRAILING_CLASS_SELECTOR = /\.([A-Za-z0-9_-]+)$/;
const SIMPLE_ID_SELECTOR = /^\s*#((?:[A-Za-z_]|-[A-Za-z_-])[A-Za-z0-9_-]*)\s*$/;

/**
 * Patches jsdom's form-control helper and inline-style mixin before "jsdom" is
 * required, because element modules destructure or mix in those exports at load
 * time.
 */
export function patchJsdomHelpers(): void {
  if (helpersInstalled) {
    return;
  }
  helpersInstalled = true;
  patchGetLabelsForLabelable();
  patchLazyInlineStyle();
}

/**
 * Patches jsdom's element prototypes after "jsdom" has loaded its class
 * hierarchy in its own dependency order.
 */
export function patchJsdomPrototypes(): void {
  if (prototypesInstalled) {
    return;
  }
  prototypesInstalled = true;
  patchLabelControlPrototype();
  patchElementMatchesPrototype();
  patchDocumentQuerySelector();
  patchDeferredStyleSheets();
}

/**
 * Installs lazy getComputedStyle and public wrapper flush hooks on a new jsdom
 * window. Keeping the flush hooks on public WebIDL prototypes avoids flushing
 * deferred <style> tags during jsdom's own internal DOM teardown.
 */
export function installFastGetComputedStyle(window: Jsdom.DOMWindow): void {
  installPublicStyleSheetFlushHooks(window);

  // Sharing one real CSSStyleDeclaration per window as the Proxy target
  // preserves instanceof checks and ES Proxy non-configurable invariants.
  const proxyTarget = new window.CSSStyleDeclaration();
  const originalGetComputedStyle = window.getComputedStyle;
  window.getComputedStyle = function fastGetComputedStyle(
    elt: Element,
    pseudoElt?: string | null,
  ): CSSStyleDeclaration {
    if (!elt || elt.nodeType !== 1) {
      return originalGetComputedStyle.call(window, elt, pseudoElt);
    }
    if (pseudoElt) {
      flushDocumentStyles(elt.ownerDocument);
      return originalGetComputedStyle.call(window, elt, pseudoElt);
    }

    let fullDeclaration: CSSStyleDeclaration | null = null;
    const eltImpl = selectorElementImplOf(elt);
    const context: ComputedStyleContext = {
      docImpl: documentImplOf(elt.ownerDocument),
      elt,
      eltImpl,
      inlineStyle: inlineStyleOf(elt, eltImpl),
      getFull: () => {
        if (!fullDeclaration) {
          flushDocumentStyles(elt.ownerDocument);
          fullDeclaration = originalGetComputedStyle.call(
            window,
            elt,
            pseudoElt,
          );
        }
        return fullDeclaration;
      },
    };
    return createLazyComputedStyle(proxyTarget, context);
  };
}

function createLazyComputedStyle(
  proxyTarget: CSSStyleDeclaration,
  context: ComputedStyleContext,
): CSSStyleDeclaration {
  const getPropertyValue = (property: string): string =>
    readComputedPropertyValue(context, property);

  return new Proxy(proxyTarget, {
    get(_target, key) {
      if (key === "getPropertyValue") {
        return getPropertyValue;
      }
      if (typeof key !== "string") {
        return readFromFull(context.getFull(), key);
      }
      return readComputedProperty(context, key);
    },
    has(_target, key) {
      return Reflect.has(context.getFull(), key);
    },
    ownKeys() {
      return Reflect.ownKeys(context.getFull());
    },
    getOwnPropertyDescriptor(_target, key) {
      return Reflect.getOwnPropertyDescriptor(context.getFull(), key);
    },
  });
}

function readComputedProperty(
  context: ComputedStyleContext,
  key: string,
): unknown {
  if (key === "display") {
    return resolveFastDisplay(context) ?? context.getFull().display;
  }
  if (key === "visibility") {
    return (
      resolveFastInherited(context, "visibility", "visibility", "visible") ??
      context.getFull().visibility
    );
  }
  if (key === "pointerEvents") {
    return (
      resolveFastInherited(
        context,
        "pointer-events",
        "pointerEvents",
        "auto",
      ) ?? context.getFull().pointerEvents
    );
  }
  const emptyCssProp = EMPTY_STRING_JS_TO_CSS.get(key);
  if (emptyCssProp) {
    const resolved = resolveFastCssProp(
      context,
      emptyCssProp,
      [emptyCssProp],
      "",
    );
    return resolved ?? readFromFull(context.getFull(), key);
  }
  const tagDependent = TAG_DEPENDENT_BY_JS.get(key);
  if (tagDependent) {
    const resolved = resolveTagDependent(context, tagDependent);
    return resolved ?? readFromFull(context.getFull(), key);
  }
  if (UNDEFINED_PROP_JS_NAMES.has(key)) {
    return undefined;
  }
  return readFromFull(context.getFull(), key);
}

function readComputedPropertyValue(
  context: ComputedStyleContext,
  property: string,
): string {
  if (property === "display") {
    return (
      resolveFastDisplay(context) ??
      context.getFull().getPropertyValue(property)
    );
  }
  if (property === "visibility") {
    return (
      resolveFastInherited(context, "visibility", "visibility", "visible") ??
      context.getFull().getPropertyValue(property)
    );
  }
  if (property === "pointer-events") {
    return (
      resolveFastInherited(
        context,
        "pointer-events",
        "pointerEvents",
        "auto",
      ) ?? context.getFull().getPropertyValue(property)
    );
  }
  if (
    EMPTY_STRING_CSS_PROPS.has(property) ||
    UNDEFINED_PROP_CSS_PROPS.has(property)
  ) {
    return (
      resolveFastCssProp(context, property, [property], "") ??
      context.getFull().getPropertyValue(property)
    );
  }
  const tagDependent = TAG_DEPENDENT_BY_CSS.get(property);
  if (tagDependent) {
    return (
      resolveTagDependent(context, tagDependent) ??
      context.getFull().getPropertyValue(property)
    );
  }
  return context.getFull().getPropertyValue(property);
}

function resolveFastDisplay(context: ComputedStyleContext): string | null {
  // Matches jsdom style-rules.js: inline style runs after sheet rules and
  // always takes precedence when non-empty.
  const inlineDisplay = context.inlineStyle?.display;
  if (inlineDisplay) {
    return CSS_WIDE_KEYWORDS.has(inlineDisplay) ? null : inlineDisplay;
  }
  const sheetMatch = resolveMatchingSheetValue(
    context.docImpl,
    context.elt,
    context.eltImpl,
    "display",
  );
  if (sheetMatch === "fallback") {
    return null;
  }
  return sheetMatch ?? defaultDisplayOf(context.elt);
}

function resolveFastInherited(
  context: ComputedStyleContext,
  cssProp: "visibility" | "pointer-events",
  jsProp: "visibility" | "pointerEvents",
  initial: string,
): string | null {
  if (
    hasMatchingSheetRule(
      context.docImpl,
      context.elt,
      context.eltImpl,
      [cssProp],
      true,
    )
  ) {
    return null;
  }
  let current: Element | null = context.elt;
  let currentImpl = context.eltImpl;
  while (current && current.nodeType === 1) {
    const value = inlineStyleOf(current, currentImpl)?.[jsProp];
    if (value) {
      return CSS_WIDE_KEYWORDS.has(value) ? null : value;
    }
    current = current.parentElement;
    currentImpl = current ? selectorElementImplOf(current) : null;
  }
  return initial;
}

function resolveFastCssProp(
  context: ComputedStyleContext,
  cssProp: string,
  sheetProps: readonly string[],
  defaultValue: string,
): string | null {
  if (
    hasMatchingSheetRule(
      context.docImpl,
      context.elt,
      context.eltImpl,
      sheetProps,
      false,
    )
  ) {
    return null;
  }
  if (context.inlineStyle) {
    const inlineValue = context.inlineStyle.getPropertyValue(cssProp);
    if (inlineValue !== "") {
      return CSS_WIDE_KEYWORDS.has(inlineValue) ? null : inlineValue;
    }
  }
  return defaultValue;
}

function resolveTagDependent(
  context: ComputedStyleContext,
  entry: TagDependentProp,
): string | null {
  const tag = context.elt.tagName;
  if (tag === "BODY" && entry.bodyDefault !== undefined) {
    return resolveFastCssProp(
      context,
      entry.cssProp,
      entry.sheetProps,
      entry.bodyDefault,
    );
  }
  if (entry.styledTags.has(tag)) {
    return null;
  }
  return resolveFastCssProp(context, entry.cssProp, entry.sheetProps, "");
}

function readFromFull(full: CSSStyleDeclaration, key: PropertyKey): unknown {
  const value: unknown = Reflect.get(full, key);
  return typeof value === "function" ? value.bind(full) : value;
}

function installPublicStyleSheetFlushHooks(window: Jsdom.DOMWindow): void {
  const docSheetsDescriptor = Object.getOwnPropertyDescriptor(
    window.Document.prototype,
    "styleSheets",
  );
  if (docSheetsDescriptor?.get) {
    const originalGetter = docSheetsDescriptor.get;
    Object.defineProperty(window.Document.prototype, "styleSheets", {
      ...docSheetsDescriptor,
      get(this: Document): unknown {
        flushDocumentStyles(this);
        return originalGetter.call(this);
      },
    });
  }

  const styleSheetDescriptor = Object.getOwnPropertyDescriptor(
    window.HTMLStyleElement.prototype,
    "sheet",
  );
  if (styleSheetDescriptor?.get) {
    const originalGetter = styleSheetDescriptor.get;
    Object.defineProperty(window.HTMLStyleElement.prototype, "sheet", {
      ...styleSheetDescriptor,
      get(this: HTMLStyleElement): unknown {
        flushSingleStyleWrapper(this);
        return originalGetter.call(this);
      },
    });
  }
}

// jsdom walks the entire DOM tree inside getLabelsForLabelable and again
// inside HTMLLabelElement.control, making getByRole O(N^2 * L) on large pages.
function patchGetLabelsForLabelable(): void {
  const NodeList: {
    createImpl(
      globalObject: object,
      args: unknown[],
      privateData: { element: RootImpl; query: () => NodeImpl[] },
    ): unknown;
  } = jsdomRequire("jsdom/lib/jsdom/living/generated/NodeList.js");

  formControls.getLabelsForLabelable = (labelable: LabelableImpl): unknown => {
    if (!formControls.isLabelable(labelable)) {
      return null;
    }
    if (!labelable._labels) {
      const root = labelable.getRootNode({});
      labelable._labels = NodeList.createImpl(root._globalObject, [], {
        element: root,
        query: () => {
          const id = labelable.getAttributeNS(null, "id");
          const ancestorLabel = findAncestorLabel(labelable);
          if (!id) {
            return ancestorLabel ? [ancestorLabel] : [];
          }
          if (typeof root.getElementsByTagName === "function") {
            const labels = root.getElementsByTagName("label");
            const matches: NodeImpl[] = [];
            for (let i = 0; i < labels.length; i++) {
              const node = labels.item(i);
              if (!node || !isLabelImpl(node)) {
                continue;
              }
              if (
                node === ancestorLabel ||
                (node.getAttributeNS(null, "for") === id &&
                  node.control === labelable)
              ) {
                matches.push(node);
              }
            }
            return matches;
          }
          const matches: NodeImpl[] = [];
          for (const descendant of domSymbolTree.treeIterator(root)) {
            if (isLabelImpl(descendant) && descendant.control === labelable) {
              matches.push(descendant);
            }
          }
          return matches;
        },
      });
    }
    return labelable._labels;
  };
}

function patchLabelControlPrototype(): void {
  const labelModule: {
    implementation: { prototype: LabelImpl };
  } = jsdomRequire("jsdom/lib/jsdom/living/nodes/HTMLLabelElement-impl.js");

  Object.defineProperty(labelModule.implementation.prototype, "control", {
    configurable: true,
    get(this: LabelImpl): NodeImpl | null {
      if (this.hasAttributeNS(null, "for")) {
        const forValue = this.getAttributeNS(null, "for");
        if (!forValue) {
          return null;
        }
        const root = this.getRootNode({});
        if (root._ids && typeof root.getElementById === "function") {
          const candidates = root._ids[forValue];
          if (!candidates || candidates.length === 0) {
            return null;
          }
          if (candidates.length === 1) {
            const target = root.getElementById(forValue);
            return target && formControls.isLabelable(target) ? target : null;
          }
        }
        for (const descendant of domSymbolTree.treeIterator(root)) {
          if (
            descendant.nodeType === 1 &&
            descendant.getAttributeNS(null, "id") === forValue
          ) {
            return formControls.isLabelable(descendant) ? descendant : null;
          }
        }
        return null;
      }
      for (const descendant of domSymbolTree.treeIterator(this)) {
        if (formControls.isLabelable(descendant)) {
          return descendant;
        }
      }
      return null;
    },
  });
}

function isLabelImpl(node: NodeImpl): node is LabelImpl {
  return node._localName === "label" && "control" in node;
}

function findAncestorLabel(labelable: NodeImpl): LabelImpl | null {
  let current = labelable.parentNode;
  while (current) {
    if (isLabelImpl(current) && !current.hasAttributeNS(null, "for")) {
      return current.control === labelable ? current : null;
    }
    current = current.parentNode;
  }
  return null;
}

// nwsapi rejects unsupported CSS selectors in Element.matches by constructing
// a fresh DOMException on every call. Caching SyntaxError rejections per
// window avoids repeated selector compilation and stack capture.
function patchElementMatchesPrototype(): void {
  const elementModule: {
    implementation: { prototype: ElementImpl };
  } = jsdomRequire("jsdom/lib/jsdom/living/nodes/Element-impl.js");
  const originalMatches = elementModule.implementation.prototype.matches;
  const badMatchesByGlobal = new WeakMap<object, Map<string, unknown>>();
  elementModule.implementation.prototype.matches = function cachedMatches(
    this: ElementImpl,
    selector: string,
  ): boolean {
    const cached = badMatchesByGlobal.get(this._globalObject)?.get(selector);
    if (cached !== undefined) {
      throw cached;
    }
    try {
      return originalMatches.call(this, selector);
    } catch (error) {
      if (isSyntaxError(error)) {
        let map = badMatchesByGlobal.get(this._globalObject);
        if (!map) {
          map = new Map();
          badMatchesByGlobal.set(this._globalObject, map);
        }
        map.set(selector, error);
      }
      throw error;
    }
  };
}

// Most DOM elements never receive inline styles. Allocating CSSStyleDeclaration
// on first .style or style-attribute access skips construction and GC churn on
// every createElement() call.
function patchLazyInlineStyle(): void {
  const {
    CSSStyleDeclaration: CssStyleCtor,
  }: {
    CSSStyleDeclaration: new (
      onChangeCallback: (newCssText: string) => void,
    ) => CSSStyleDeclaration;
  } = jsdomRequire("cssstyle");
  const mixinModule: {
    implementation: { prototype: InlineStyleMixinImpl };
  } = jsdomRequire(
    "jsdom/lib/jsdom/living/nodes/ElementCSSInlineStyle-impl.js",
  );
  const proto = mixinModule.implementation.prototype;
  proto._initElementCSSInlineStyle = function initLazyInlineStyle(
    this: InlineStyleMixinImpl,
  ): void {
    this._settingCssText = false;
    this._lazyStyle = null;
  };
  Object.defineProperty(proto, "_style", {
    configurable: true,
    get(this: InlineStyleMixinImpl): CSSStyleDeclaration {
      if (!this._lazyStyle) {
        this._lazyStyle = new CssStyleCtor((newCssText) => {
          if (!this._settingCssText) {
            this._settingCssText = true;
            this.setAttributeNS(null, "style", newCssText);
            this._settingCssText = false;
          }
        });
      }
      return this._lazyStyle;
    },
  });
}

// nwsapi walks the full DOM tree for #id selectors because jsdom sets
// IDS_DUPES: true. When zero or one element carries the id, document._ids
// resolves it in O(1) while duplicates fall back to nwsapi for tree order.
function patchDocumentQuerySelector(): void {
  const docModule: {
    implementation: { prototype: DocumentImpl };
  } = jsdomRequire("jsdom/lib/jsdom/living/nodes/Document-impl.js");
  const originalQuerySelector =
    docModule.implementation.prototype.querySelector;
  docModule.implementation.prototype.querySelector =
    function fastDocumentQuerySelector(
      this: DocumentImpl,
      selectors: string,
    ): NodeImpl | null {
      const simpleId = SIMPLE_ID_SELECTOR.exec(selectors);
      if (simpleId && this._ids && typeof this.getElementById === "function") {
        const candidates = this._ids[simpleId[1]];
        if (!candidates || candidates.length === 0) {
          return null;
        }
        if (candidates.length === 1) {
          return this.getElementById(simpleId[1]);
        }
      }
      return originalQuerySelector.call(this, selectors);
    };
}

// Defer rrweb-cssom parsing of Mantine's CSS-variable and non-screen @media
// sheets until public code inspects style.sheet, document.styleSheets or a
// custom property.
function patchDeferredStyleSheets(): void {
  const styleModule: {
    implementation: { prototype: StyleElementImpl };
  } = jsdomRequire("jsdom/lib/jsdom/living/nodes/HTMLStyleElement-impl.js");
  const {
    removeStylesheet,
  }: {
    removeStylesheet(sheet: unknown, element: StyleElementImpl): void;
  } = jsdomRequire("jsdom/lib/jsdom/living/helpers/stylesheets.js");

  const origUpdate = styleModule.implementation.prototype._updateAStyleBlock;
  originalUpdateStyleBlock = origUpdate;

  styleModule.implementation.prototype._updateAStyleBlock =
    function deferredUpdateAStyleBlock(this: StyleElementImpl): void {
      deferredStylesByDoc.get(this._ownerDocument)?.delete(this);
      if (this.sheet) {
        removeStylesheet(this.sheet, this);
      }
      if (!this.isConnected || !this._ownerDocument._defaultView) {
        return;
      }
      if (shouldDeferStyleElement(this)) {
        let deferred = deferredStylesByDoc.get(this._ownerDocument);
        if (!deferred) {
          deferred = new Set();
          deferredStylesByDoc.set(this._ownerDocument, deferred);
        }
        deferred.add(this);
        return;
      }
      origUpdate.call(this);
    };
}

function shouldDeferStyleElement(element: StyleElementImpl): boolean {
  const mantineKind = element.getAttributeNS(null, "data-mantine-styles");
  return mantineKind !== null && DEFERRED_MANTINE_STYLE_VALUES.has(mantineKind);
}

function isDocumentImpl(value: unknown): value is DocumentImpl {
  return typeof value === "object" && value !== null && "styleSheets" in value;
}

function isStyleElementImpl(value: unknown): value is StyleElementImpl {
  return (
    typeof value === "object" && value !== null && "_updateAStyleBlock" in value
  );
}

function isSelectorElementImpl(value: unknown): value is SelectorElementImpl {
  return (
    typeof value === "object" && value !== null && "_ownerDocument" in value
  );
}

function documentImplOf(
  document: Document | null | undefined,
): DocumentImpl | null {
  if (!document) {
    return null;
  }
  const docImpl = idlUtils.implForWrapper(document);
  return isDocumentImpl(docImpl) ? docImpl : null;
}

function selectorElementImplOf(element: Element): SelectorElementImpl | null {
  const impl = idlUtils.implForWrapper(element);
  return isSelectorElementImpl(impl) ? impl : null;
}

function flushSingleStyleWrapper(element: HTMLStyleElement): void {
  const styleImpl = idlUtils.implForWrapper(element);
  if (!isStyleElementImpl(styleImpl) || !originalUpdateStyleBlock) {
    return;
  }
  const removed =
    deferredStylesByDoc.get(styleImpl._ownerDocument)?.delete(styleImpl) ??
    false;
  if (!removed || !styleImpl.isConnected) {
    return;
  }
  originalUpdateStyleBlock.call(styleImpl);
}

function flushDocumentStyles(document: Document | null | undefined): void {
  const docImpl = documentImplOf(document);
  if (!docImpl || !originalUpdateStyleBlock) {
    return;
  }
  const deferred = deferredStylesByDoc.get(docImpl);
  if (!deferred || deferred.size === 0) {
    return;
  }
  const pending = [...deferred];
  deferred.clear();
  for (const styleImpl of pending) {
    if (styleImpl.isConnected) {
      originalUpdateStyleBlock.call(styleImpl);
    }
  }
}

function resolveMatchingSheetValue(
  docImpl: DocumentImpl | null,
  element: Element,
  elementImpl: SelectorElementImpl | null,
  cssProp: string,
): string | "fallback" | null {
  const sheets = docImpl?._styleSheets;
  if (!sheets || sheets.length === 0) {
    return null;
  }
  let matched: string | null = null;
  for (let i = 0; i < sheets.length; i++) {
    const sheet = sheets.item(i);
    if (!sheet) {
      continue;
    }
    const ruleCount = sheet.cssRules?.length ?? 0;
    if (ruleCount === 0) {
      continue;
    }
    const rules = getSheetRuleIndex(sheet, ruleCount).byProperty.get(cssProp);
    if (!rules || rules.length === 0) {
      continue;
    }
    for (const rule of rules) {
      if (!ruleMatches(rule, element, elementImpl)) {
        continue;
      }
      if (CSS_WIDE_KEYWORDS.has(rule.value)) {
        return "fallback";
      }
      matched = rule.value;
    }
  }
  return matched;
}

function hasMatchingSheetRule(
  docImpl: DocumentImpl | null,
  element: Element,
  elementImpl: SelectorElementImpl | null,
  cssProps: readonly string[],
  inherited: boolean,
): boolean {
  const sheets = docImpl?._styleSheets;
  if (!sheets || sheets.length === 0) {
    return false;
  }
  for (let i = 0; i < sheets.length; i++) {
    const sheet = sheets.item(i);
    if (!sheet) {
      continue;
    }
    const ruleCount = sheet.cssRules?.length ?? 0;
    if (ruleCount === 0) {
      continue;
    }
    const byProperty = getSheetRuleIndex(sheet, ruleCount).byProperty;
    for (const cssProp of cssProps) {
      const rules = byProperty.get(cssProp);
      if (!rules || rules.length === 0) {
        continue;
      }
      if (!inherited) {
        if (anyRuleMatches(rules, element, elementImpl)) {
          return true;
        }
        continue;
      }
      let current: Element | null = element;
      let currentImpl = elementImpl;
      while (current && current.nodeType === 1) {
        if (anyRuleMatches(rules, current, currentImpl)) {
          return true;
        }
        current = current.parentElement;
        currentImpl = current ? selectorElementImplOf(current) : null;
      }
    }
  }
  return false;
}

function getSheetRuleIndex(
  sheet: StyleSheetLike,
  ruleCount: number,
): SheetRuleIndex {
  const existing = sheetRuleIndexes.get(sheet);
  if (existing && existing.ruleCount === ruleCount) {
    return existing;
  }
  const byProperty = new Map<string, IndexedRule[]>();
  const rules = sheet.cssRules;
  if (rules) {
    for (let i = 0; i < ruleCount; i++) {
      const rule = rules[i];
      if (!rule) {
        continue;
      }
      if (rule.media) {
        // Matches jsdom style-rules.js: @media only applies when "screen" is listed.
        if (
          Array.prototype.indexOf.call(rule.media, "screen") !== -1 &&
          rule.cssRules
        ) {
          for (let j = 0; j < rule.cssRules.length; j++) {
            const inner = rule.cssRules[j];
            if (inner) {
              indexStyleRule(byProperty, inner);
            }
          }
        }
      } else {
        indexStyleRule(byProperty, rule);
      }
    }
  }
  const built: SheetRuleIndex = { ruleCount, byProperty };
  sheetRuleIndexes.set(sheet, built);
  return built;
}

function indexStyleRule(
  byProperty: Map<string, IndexedRule[]>,
  rule: CssRuleLike,
): void {
  const { selectorText, style } = rule;
  if (!selectorText || !style || style.length === 0) {
    return;
  }
  const classMatch = extractRequiredClass(selectorText);
  for (let i = 0; i < style.length; i++) {
    const prop = style[i];
    if (!prop || prop.startsWith("--")) {
      continue;
    }
    const indexed: IndexedRule = {
      selector: selectorText,
      requiredClass: classMatch.requiredClass,
      isSimpleClass: classMatch.isSimpleClass,
      value: style.getPropertyValue(prop),
    };
    let list = byProperty.get(prop);
    if (!list) {
      list = [];
      byProperty.set(prop, list);
    }
    list.push(indexed);
  }
}

// Extracts a class name that the target element itself must carry for the
// selector to match, skipping selectors with commas or pseudo-classes/functions.
function extractRequiredClass(selector: string): {
  requiredClass: string | null;
  isSimpleClass: boolean;
} {
  const trimmed = selector.trim();
  const simple = SIMPLE_CLASS_SELECTOR.exec(trimmed);
  if (simple) {
    return { requiredClass: simple[1], isSimpleClass: true };
  }
  if (
    trimmed.includes(",") ||
    trimmed.includes(":") ||
    trimmed.includes("[") ||
    trimmed.includes("(") ||
    trimmed.includes("\\")
  ) {
    return { requiredClass: null, isSimpleClass: false };
  }
  const trailing = TRAILING_CLASS_SELECTOR.exec(trimmed);
  return {
    requiredClass: trailing ? trailing[1] : null,
    isSimpleClass: false,
  };
}

function ruleMatches(
  rule: IndexedRule,
  element: Element,
  elementImpl: SelectorElementImpl | null,
): boolean {
  if (
    rule.requiredClass !== null &&
    !element.classList.contains(rule.requiredClass)
  ) {
    return false;
  }
  if (rule.isSimpleClass) {
    return true;
  }
  if (!elementImpl) {
    return true;
  }
  return selectorsHelper.matchesDontThrow(elementImpl, rule.selector);
}

function anyRuleMatches(
  rules: IndexedRule[],
  element: Element,
  elementImpl: SelectorElementImpl | null,
): boolean {
  for (const rule of rules) {
    if (ruleMatches(rule, element, elementImpl)) {
      return true;
    }
  }
  return false;
}

function isInlineStyleLike(value: unknown): value is InlineStyleLike {
  return (
    typeof value === "object" &&
    value !== null &&
    "getPropertyValue" in value &&
    typeof Reflect.get(value, "getPropertyValue") === "function"
  );
}

function inlineStyleOf(
  element: Element,
  elementImpl: SelectorElementImpl | null,
): InlineStyleLike | undefined {
  if (elementImpl && "_lazyStyle" in elementImpl) {
    return elementImpl._lazyStyle ?? undefined;
  }
  if ("style" in element) {
    const style: unknown = Reflect.get(element, "style");
    if (isInlineStyleLike(style)) {
      return style;
    }
  }
  return undefined;
}

function defaultDisplayOf(element: Element): string {
  if (element.hasAttribute("hidden")) {
    return "none";
  }
  const tag = element.tagName;
  if (tag === "INPUT") {
    return element.getAttribute("type")?.toLowerCase() === "hidden"
      ? "none"
      : "inline-block";
  }
  if (tag === "DIALOG") {
    return element.hasAttribute("open") ? "" : "none";
  }
  if (tag === "RT") {
    return element.parentElement?.tagName === "RUBY" ? "block" : "";
  }
  if (tag === "RP") {
    return element.parentElement?.tagName === "RUBY" ? "none" : "";
  }
  if (NONE_DISPLAY_TAGS.has(tag)) {
    return "none";
  }
  if (BLOCK_DISPLAY_TAGS.has(tag)) {
    return "block";
  }
  // jsdom 26 leaves display as "" for inline tags like span, svg and label.
  return SPECIAL_DISPLAY_TAGS.get(tag) ?? "";
}

function isSyntaxError(error: unknown): boolean {
  return (
    typeof error === "object" &&
    error !== null &&
    "name" in error &&
    error.name === "SyntaxError"
  );
}
