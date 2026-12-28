import { getter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";

type NativeFunction = (...args: unknown[]) => unknown;

const PARENT_NODE_GETTER = getter(Node.prototype, "parentNode");
const IS_CONNECTED_GETTER = getter(Node.prototype, "isConnected");

/** On a custom element, `node.parentNode` can run the plugin's code. */
export function getParentNode(node: Node): Node | null {
  const parent = PARENT_NODE_GETTER?.call(node);
  return parent instanceof Node ? parent : null;
}

// If a way to make a node is missing here, the plugin gets an empty replacement
// for its own node. What the sandbox blocks, and nodes made inside one of the
// plugin's nodes, need no entry.
const NODE_CREATORS = new Set<unknown>([
  Document.prototype.createElement,
  Document.prototype.createElementNS,
  Document.prototype.createTextNode,
  Document.prototype.createComment,
  Document.prototype.createDocumentFragment,
  Document.prototype.createCDATASection,
  Document.prototype.importNode,
  DOMImplementation.prototype.createDocument,
  DOMImplementation.prototype.createHTMLDocument,
  Node.prototype.cloneNode,
  Range.prototype.cloneContents,
  Range.prototype.extractContents,
  Text.prototype.splitText,
  getter(HTMLTemplateElement.prototype, "content"),
  Audio,
  Comment,
  DocumentFragment,
  Image,
  Option,
  Text,
  // the class of a custom element extends one of these, and its constructor gets
  // the element before anything else returns it
  ...Object.getOwnPropertyNames(window)
    .filter((name) => /^HTML\w*Element$/.test(name))
    .map((name): unknown => Reflect.get(window, name)),
]);

const SURROUND_CONTENTS = Range.prototype.surroundContents;

/**
 * Keeps track of the nodes that belong to one plugin, so that a node that is off
 * the page can be told apart from the host's.
 */
export class PluginNodes {
  private readonly nodes = new WeakSet<Node>();

  add<T extends Node>(node: T): T {
    this.nodes.add(node);
    return node;
  }

  /** Whether the plugin owns the node, or a node that the node is inside of. */
  hasNodeOrAncestor(node: Node): boolean {
    let current: Node | null = node;
    while (current) {
      if (this.nodes.has(current)) {
        return true;
      }
      current =
        current instanceof ShadowRoot ? current.host : getParentNode(current);
    }
    return false;
  }

  /**
   * Returns the function that the plugin gets instead of `native`.
   * `distorted` is what the other sandbox rules made of it.
   */
  distort(native: object, distorted: object): object {
    if (native === SURROUND_CONTENTS) {
      return this.guardSurroundContents();
    }
    return NODE_CREATORS.has(native) ? this.trackResult(distorted) : distorted;
  }

  // A range over the page would move the host's nodes into one of the plugin's.
  private guardSurroundContents() {
    const isPluginNode = (node: Node) => this.hasNodeOrAncestor(node);

    return function surroundContents(this: Range, newParent: Node) {
      if (!isPluginNode(this.commonAncestorContainer)) {
        throw new Error("blocked Range.surroundContents outside the plugin");
      }
      return SURROUND_CONTENTS.call(this, newParent);
    };
  }

  // A proxy, as some of the creators are constructors with static properties
  private trackResult(creator: object): object {
    // only functions are in `NODE_CREATORS`
    return new Proxy(creator as NativeFunction, {
      apply: (target, thisArg: unknown, args: unknown[]) => {
        const result = Reflect.apply(target, thisArg, args);
        if (result instanceof Node && !this.isFromHost(creator, thisArg)) {
          this.add(result);
        }
        return result;
      },
      construct: (target, args: unknown[], newTarget) => {
        const result: unknown = Reflect.construct(target, args, newTarget);
        if (!(result instanceof Node)) {
          throw new Error("expected a node");
        }
        // an element that is on the page already can be the host's
        return IS_CONNECTED_GETTER?.call(result) ? result : this.add(result);
      },
    });
  }

  // The plugin can read every node it owns, so owning a copy of the host's page
  // would leak the page to it.
  private isFromHost(creator: object, source: unknown) {
    return (
      (creator === Node.prototype.cloneNode && source === document) ||
      (source instanceof Range &&
        !this.hasNodeOrAncestor(source.commonAncestorContainer))
    );
  }
}
