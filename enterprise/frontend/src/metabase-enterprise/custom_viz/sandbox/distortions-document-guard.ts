import type { CustomVizPluginId } from "metabase-types/api";

// A custom visualization creates and queries its own nodes through `document`;
// it needs none of its other methods. Every `Document.prototype` method not on
// the allowlist below is replaced with a stand-in that throws, so methods are
// refused by default rather than listed one by one.
const ALLOWED_DOCUMENT_METHODS: ReadonlySet<string> = new Set([
  // node factories the chart needs
  "createElement",
  "createElementNS",
  "createTextNode",
  "createComment",
  "createDocumentFragment",
  "createCDATASection",
  "createProcessingInstruction",
  "createAttribute",
  "createAttributeNS",
  "createRange",
  "createTreeWalker",
  "createNodeIterator",
  "createEvent",
  "importNode",
  "adoptNode",
  // lookups: the per-node decoy still neutralises any host node they return
  "getElementById",
  "querySelector",
  "querySelectorAll",
  "getElementsByClassName",
  "getElementsByTagName",
  "getElementsByTagNameNS",
  "elementFromPoint",
  "elementsFromPoint",
  "hasFocus",
]);

// Every `Document.prototype` method reference, mapped to its name, captured at
// load so the rule matches the exact function the plugin is handed.
const DOCUMENT_METHODS: ReadonlyMap<unknown, string> = new Map(
  Object.entries(Object.getOwnPropertyDescriptors(Document.prototype))
    .filter(
      ([name, descriptor]) =>
        name !== "constructor" && typeof descriptor.value === "function",
    )
    .map(([name, descriptor]) => [descriptor.value as unknown, name] as const),
);

/**
 * If `value` is a `Document.prototype` method that a chart has no business
 * calling, returns a stand-in that throws; otherwise `undefined` so the next
 * rule runs.
 */
export function guardDocumentMember(
  value: object,
  pluginId: CustomVizPluginId,
): object | undefined {
  const name = DOCUMENT_METHODS.get(value);
  if (name === undefined || ALLOWED_DOCUMENT_METHODS.has(name)) {
    return undefined;
  }
  return function blockedDocumentMethod(): never {
    throw new Error(
      `[plugin ${pluginId}] blocked document.${name}: not allowed in the custom visualization sandbox`,
    );
  };
}
