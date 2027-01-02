type NativeFunction = (...args: unknown[]) => unknown;

const getGetter = (prototype: object, key: string) =>
  Object.getOwnPropertyDescriptor(prototype, key)?.get;

// Every way to get a node that is not inside another node yet, apart from the
// ones that the sandbox blocks (see `distortions-blocked-apis`). Text set through
// `textContent`, markup set through `innerHTML`, and the like need no entry:
// those nodes are already inside one of the plugin's nodes.
const NODE_CREATORS = new Set<unknown>([
  Document.prototype.createElement,
  Document.prototype.createElementNS,
  Document.prototype.createTextNode,
  Document.prototype.createComment,
  Document.prototype.createDocumentFragment,
  Document.prototype.importNode,
  DOMImplementation.prototype.createDocument,
  DOMImplementation.prototype.createHTMLDocument,
  Node.prototype.cloneNode,
  Range.prototype.cloneContents,
  Range.prototype.extractContents,
  Text.prototype.splitText,
  getGetter(HTMLTemplateElement.prototype, "content"),
  Comment,
  DocumentFragment,
  Image,
  Option,
  Text,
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
  has(node: Node): boolean {
    let current: Node | null = node;
    while (current) {
      if (this.nodes.has(current)) {
        return true;
      }
      current =
        current instanceof ShadowRoot ? current.host : current.parentNode;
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

  // A proxy, as some of the creators are constructors with static properties
  private trackResult(creator: object): object {
    // only functions are in `NODE_CREATORS`
    return new Proxy(creator as NativeFunction, {
      apply: (target, thisArg, args) => {
        const result = Reflect.apply(target, thisArg, args);
        if (result instanceof Node && !this.isFromHost(creator, thisArg)) {
          this.add(result);
        }
        return result;
      },
      construct: (target, args, newTarget) => {
        const result: unknown = Reflect.construct(target, args, newTarget);
        if (!(result instanceof Node)) {
          throw new Error("expected a node");
        }
        return this.add(result);
      },
    });
  }

  // The plugin gets the real document, and can make a range over the whole page
  private isFromHost(creator: object, source: unknown) {
    return (
      (creator === Node.prototype.cloneNode && source === document) ||
      (source instanceof Range && !this.has(source.commonAncestorContainer))
    );
  }

  // It moves what the range selects into the given node. With a range over the
  // page, that would put the host's nodes inside one of the plugin's.
  private guardSurroundContents() {
    const isPluginNode = (node: Node) => this.has(node);

    return function surroundContents(this: Range, newParent: Node) {
      if (!isPluginNode(this.commonAncestorContainer)) {
        throw new Error("blocked Range.surroundContents outside the plugin");
      }
      return SURROUND_CONTENTS.call(this, newParent);
    };
  }
}
