import { makeSandboxDistortionCallback } from "metabase/utils/scripts-sandbox";
import { setter } from "metabase/utils/scripts-sandbox/distortions-blocked-apis";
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
import { PluginNodes } from "./plugin-nodes";

// A custom visualization is a chart: it never needs the `message` events that
// the host page receives.
const CUSTOM_VIZ_BLOCKED_EVENT_TYPES: ReadonlySet<string> = new Set([
  ...GLOBAL_BLOCKED_EVENT_TYPES,
  "message",
]);

// `onmessage` on a body or frameset element sets the handler of the window, so
// those setters must be blocked too.
const ON_MESSAGE_SETTERS = new Set<unknown>(
  [
    setter(window, "onmessage"),
    setter(Window.prototype, "onmessage"),
    setter(HTMLBodyElement.prototype, "onmessage"),
    setter(HTMLFrameSetElement.prototype, "onmessage"),
  ].filter(Boolean),
);

/**
 * Custom-viz Near Membrane distortion callback.
 *
 * Composes, in the order the callback tries them:
 *   1. Custom-viz-only DOM scoping (`getSafeSandboxDomNode`,
 *      `activeElementDistortion`) keyed on `data-plugin-sandbox=<pluginId>`.
 *   2. The block on global event listeners: the shared event types, and
 *      `message`.
 *   3. The shared sandbox callback from `utils/scripts-sandbox`, which blocks
 *      network egress, sanitizes DOM mutations, and blocks dangerous element
 *      creates and the handler properties of the shared event types.
 *   4. The record of the plugin's own nodes, so that a node that is off the page
 *      is real only when the plugin made it, and the plugin can't move the host's
 *      nodes into its own.
 */
export function makeDistortionCallback(pluginId: CustomVizPluginId) {
  const sharedDistortion = makeSandboxDistortionCallback(`plugin ${pluginId}`);
  const pluginNodes = new PluginNodes();
  const addEventListener = addEventListenerDistortion(
    `plugin ${pluginId}`,
    CUSTOM_VIZ_BLOCKED_EVENT_TYPES,
  );

  // like the browser, takes a call without a target as a call on the window
  function pluginAddEventListener(
    this: EventTarget | undefined,
    ...args: Parameters<typeof addEventListener>
  ) {
    return addEventListener.apply(this ?? window, args);
  }

  return function distortionCallback(value: object): object {
    if (isDomNode(value)) {
      return getSafeSandboxDomNode(value, pluginId, pluginNodes);
    }

    if (value === ACTIVE_ELEMENT_GETTER) {
      return activeElementDistortion(pluginId);
    }

    if (value === ADD_EVENT_LISTENER) {
      return pluginAddEventListener;
    }

    if (ON_MESSAGE_SETTERS.has(value)) {
      return function blockedOnMessageSetter() {
        throw new Error(`[plugin ${pluginId}] blocked API call: set onmessage`);
      };
    }

    return pluginNodes.distort(value, sharedDistortion(value));
  };
}
