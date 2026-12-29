import { makeSandboxDistortionCallback } from "metabase/utils/scripts-sandbox";
import { coerceToString } from "metabase/utils/scripts-sandbox/coerce";
import {
  ADD_EVENT_LISTENER,
  GLOBAL_BLOCKED_EVENT_TYPES,
  addEventListenerDistortion,
} from "metabase/utils/scripts-sandbox/distortions-event";
import type { CustomVizPluginId } from "metabase-types/api";

import {
  ACTIVE_ELEMENT_GETTER,
  activeElementDistortion,
  getSafeSandboxDomNode,
  isDomNode,
} from "./distortions-dom-read";
import { PluginMessages } from "./plugin-messages";
import { PluginNodes } from "./plugin-nodes";

// A chart never needs the `message` events that the host page receives.
const CUSTOM_VIZ_BLOCKED_EVENT_TYPES: ReadonlySet<string> = new Set([
  ...GLOBAL_BLOCKED_EVENT_TYPES,
  "message",
]);

/** What the plugin gets instead of `value`, or `undefined` to try the next rule. */
type DistortionRule = (value: object) => object | undefined;

// The Observable `when` API reaches window "message" events without passing
// through the addEventListener gate, and a chart never needs it. Captured at
// load so the rule matches the exact reference the plugin receives.
const EVENT_TARGET_WHEN: unknown = Object.getOwnPropertyDescriptor(
  EventTarget.prototype,
  "when",
)?.value;

// Serializing the document returns the whole host page as a string, which skips
// the per-node DOM filter. Captured at load to match the plugin's reference.
const SERIALIZE_TO_STRING = XMLSerializer.prototype.serializeToString;

// `document.evaluate` (XPath) can return the host page's text as a plain string
// the per-node DOM filter never sees; a chart never needs XPath.
const DOCUMENT_EVALUATE: unknown = Object.getOwnPropertyDescriptor(
  Document.prototype,
  "evaluate",
)?.value;

/**
 * Custom-viz Near Membrane distortion callback.
 *
 * Composes:
 *   1. Custom-viz-only DOM scoping (`getSafeSandboxDomNode`,
 *      `activeElementDistortion`) keyed on `data-plugin-sandbox=<pluginId>`.
 *   2. The shared sandbox callback from `utils/scripts-sandbox`, which blocks
 *      network egress, sanitizes DOM mutations, and blocks dangerous element
 *      creates and event listeners.
 *   3. The plugin's own nodes and window messages, kept apart from the host's.
 */
export function makeDistortionCallback(pluginId: CustomVizPluginId) {
  const sharedDistortion = makeSandboxDistortionCallback(`plugin ${pluginId}`);
  const pluginNodes = new PluginNodes();
  const pluginMessages = new PluginMessages();
  const addEventListener = addEventListenerDistortion(
    `plugin ${pluginId}`,
    CUSTOM_VIZ_BLOCKED_EVENT_TYPES,
  );

  // like the browser, takes a call without a target as a call on the window
  function pluginAddEventListener(
    this: EventTarget | undefined,
    ...[type, listener, options]: Parameters<typeof addEventListener>
  ) {
    const target = this ?? window;
    const eventType = coerceToString(type);
    if (target === window && eventType === "message") {
      return pluginMessages.addListener(listener, options);
    }
    return addEventListener.call(target, eventType, listener, options);
  }

  // The plugin can still serialize its own nodes; only the document is refused.
  function guardDocumentSerialization(this: XMLSerializer, root: Node): string {
    if (root === document) {
      throw new Error(
        `[plugin ${pluginId}] blocked XMLSerializer.serializeToString: document`,
      );
    }
    return SERIALIZE_TO_STRING.call(this, root);
  }

  const domNodeRule: DistortionRule = (value) =>
    isDomNode(value)
      ? getSafeSandboxDomNode(value, pluginId, pluginNodes)
      : undefined;
  const activeElementRule: DistortionRule = (value) =>
    value === ACTIVE_ELEMENT_GETTER
      ? activeElementDistortion(pluginId)
      : undefined;
  const addEventListenerRule: DistortionRule = (value) =>
    value === ADD_EVENT_LISTENER ? pluginAddEventListener : undefined;
  const whenRule: DistortionRule = (value) =>
    value === EVENT_TARGET_WHEN
      ? () => {
          throw new Error(
            `[plugin ${pluginId}] blocked API call: EventTarget.when`,
          );
        }
      : undefined;
  const evaluateRule: DistortionRule = (value) =>
    value === DOCUMENT_EVALUATE
      ? () => {
          throw new Error(
            `[plugin ${pluginId}] blocked API call: Document.evaluate`,
          );
        }
      : undefined;
  const messageRule: DistortionRule = (value) => pluginMessages.distort(value);
  const serializeRule: DistortionRule = (value) =>
    value === SERIALIZE_TO_STRING ? guardDocumentSerialization : undefined;

  const defaultRule: DistortionRule = (value) =>
    pluginNodes.distort(value, sharedDistortion(value));

  const rules: DistortionRule[] = [
    domNodeRule,
    activeElementRule,
    addEventListenerRule,
    whenRule,
    evaluateRule,
    messageRule,
    serializeRule,
  ];

  return function distortionCallback(value: object): object {
    // The default is last and always returns, so the loop always returns.
    // A rule returns `undefined` to pass; any other value (even a falsy one,
    // like `document.all`) is a real replacement.
    for (const rule of [...rules, defaultRule]) {
      const distorted = rule(value);
      if (distorted !== undefined) {
        return distorted;
      }
    }
    throw new Error(`[plugin ${pluginId}] no distortion produced`);
  };
}
