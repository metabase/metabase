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

// A custom visualization is a chart: it never needs the `message` events that
// the host page receives. On the window it gets its own instead, from
// `PluginMessages`.
const CUSTOM_VIZ_BLOCKED_EVENT_TYPES: ReadonlySet<string> = new Set([
  ...GLOBAL_BLOCKED_EVENT_TYPES,
  "message",
]);

/**
 * Custom-viz Near Membrane distortion callback.
 *
 * Composes, in the order the callback tries them:
 *   1. Custom-viz-only DOM scoping (`getSafeSandboxDomNode`,
 *      `activeElementDistortion`) keyed on `data-plugin-sandbox=<pluginId>`.
 *   2. The block on global event listeners: the shared event types, and
 *      `message`. On the window, `PluginMessages` stands in for `message`.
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

    const messageDistortion = pluginMessages.distort(value);
    if (messageDistortion) {
      return messageDistortion;
    }

    return pluginNodes.distort(value, sharedDistortion(value));
  };
}
