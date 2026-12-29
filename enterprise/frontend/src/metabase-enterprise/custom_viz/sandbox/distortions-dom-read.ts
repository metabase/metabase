import { BLOCKED_TAGS } from "metabase/utils/scripts-sandbox";
import { getter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";
import type { CustomVizPluginId } from "metabase-types/api";

import { type PluginNodes, getParentNode } from "./plugin-nodes";

// The properties of a custom element can run the plugin's code, so these are the
// browser's own functions
const CLOSEST = Element.prototype.closest;
const NODE_NAME_GETTER = getter(Node.prototype, "nodeName");
const NODE_TYPE_GETTER = getter(Node.prototype, "nodeType");

// DOM scoping is custom-viz-specific: each custom-viz plugin renders inside
// its own `<div data-plugin-sandbox="<id>">…</div>` container, and every Node
// crossing the membrane is filtered against that selector. Nodes inside the
// plugin's container pass through real; nodes outside (sibling cards, the
// dashboard's chrome, anywhere in the host DOM) are replaced with detached
// decoys of the same kind so the plugin can't read or mutate host UI.
//
// Why this filters on Node, not just Element:
//
// `Document` is itself a Node — not an Element — and is also the obvious
// root for `createTreeWalker(document, …)`, `createNodeIterator(document, …)`,
// `MutationObserver.observe(document, …)`, and `Range.setStart(document, 0)`.
// An Element-only filter would leave those APIs walking the entire host
// DOM and surfacing real host Text/Comment nodes.
//
// The host's nodes can be off the page too, so a node there is real only when
// it belongs to the plugin.

const PLUGIN_SANDBOX_ATTR = "data-plugin-sandbox";

export const ACTIVE_ELEMENT_GETTER = Object.getOwnPropertyDescriptor(
  Document.prototype,
  "activeElement",
)?.get;

export function getSafeSandboxDomNode(
  node: Node,
  pluginId: CustomVizPluginId,
  pluginNodes: PluginNodes,
): Node {
  try {
    if (node === document) {
      return node;
    }

    const selector = `[${PLUGIN_SANDBOX_ATTR}="${pluginId}"]`;
    const ownerElement = getOwnerElement(node);
    const isInContainer = Boolean(
      ownerElement && CLOSEST.call(ownerElement, selector),
    );
    const isOwnOffPage =
      !document.contains(node) && pluginNodes.hasNodeOrAncestor(node);

    if (isInContainer || isOwnOffPage) {
      return pluginNodes.add(node);
    }

    return makeDecoyNode(pluginNodes, node);
  } catch {
    return node;
  }
}

function getOwnerElement(node: Node): Element | null {
  if (node instanceof Element) {
    return node;
  }

  // text, comment, document fragment
  const parent = getParentNode(node);
  return parent instanceof Element ? parent : null;
}

// `document.activeElement` crosses the membrane and would otherwise be
// replaced with a decoy when focus is on host UI — noisy and confusing for
// libraries (notably React) that probe activeElement during rendering.
// Return null when the focused element is outside the plugin's subtree, so
// the plugin sees "nothing focused inside my React tree" rather than a fake
// element.
export function activeElementDistortion(pluginId: CustomVizPluginId) {
  return function activeElement(this: Document): Element | null {
    // Unjustified type cast. FIXME
    const el = ACTIVE_ELEMENT_GETTER!.call(this) as Element | null;
    if (!el) {
      return null;
    }
    const inSandbox = el.closest(`[${PLUGIN_SANDBOX_ATTR}="${pluginId}"]`);
    return inSandbox ? el : null;
  };
}

export function isDomNode(obj: unknown): obj is Node {
  if (typeof obj === "object" && obj instanceof Node) {
    try {
      return NODE_NAME_GETTER?.call(obj) !== undefined;
    } catch (e) {
      return false;
    }
  }
  return false;
}

function createDecoyForNode(node: Node): Node {
  switch (NODE_TYPE_GETTER?.call(node)) {
    case Node.ELEMENT_NODE: {
      const tagName = String(NODE_NAME_GETTER?.call(node)).toLowerCase();
      // a tag with a dash can be a custom element, whose code runs when it's made
      const decoyTag =
        BLOCKED_TAGS.has(tagName) || tagName.includes("-") ? "div" : tagName;
      const decoy = document.createElement(decoyTag);
      decoy.setAttribute("data-plugin-sandbox-decoy", "true");
      decoy.setAttribute("id", "sandbox-decoy");
      return decoy;
    }
    case Node.TEXT_NODE:
    case Node.CDATA_SECTION_NODE:
      return document.createTextNode("");
    case Node.COMMENT_NODE:
      return document.createComment("");
    case Node.DOCUMENT_FRAGMENT_NODE:
      return document.createDocumentFragment();
    // A clone of the host Document would otherwise pass through whole, so the
    // per-node Node filter that decoys host nodes never gets to see them.
    case Node.DOCUMENT_NODE:
      return document.implementation.createHTMLDocument("");
    default:
      return node;
  }
}

function makeDecoyNode(pluginNodes: PluginNodes, node: Node): Node {
  const decoy = createDecoyForNode(node);
  if (decoy === node) {
    return node;
  }

  return pluginNodes.add(decoy);
}
