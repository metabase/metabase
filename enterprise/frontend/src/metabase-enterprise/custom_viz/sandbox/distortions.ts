import { makeSandboxDistortionCallback } from "metabase/utils/scripts-sandbox";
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

// A custom visualization is a chart: it never needs to receive `message` events
// on the window or document. Block `message` on top of the shared blocked-event
// set, by both routes a script has: `addEventListener("message", ...)` and the
// `onmessage` handler property.
const CUSTOM_VIZ_BLOCKED_EVENT_TYPES: ReadonlySet<string> = new Set([
  ...GLOBAL_BLOCKED_EVENT_TYPES,
  "message",
]);

// The `onmessage` handler setter lives on the window instance and on the
// WindowEventHandlers mixin (HTMLBodyElement, HTMLFrameSetElement). Capture
// every reference the membrane might hand us so the property route is blocked too.
const ON_MESSAGE_SETTERS = new Set<unknown>(
  [
    Object.getOwnPropertyDescriptor(window, "onmessage"),
    Object.getOwnPropertyDescriptor(Window.prototype, "onmessage"),
    Object.getOwnPropertyDescriptor(HTMLBodyElement.prototype, "onmessage"),
    Object.getOwnPropertyDescriptor(HTMLFrameSetElement.prototype, "onmessage"),
  ]
    .map((descriptor) => descriptor?.set)
    .filter(Boolean),
);

/**
 * Custom-viz Near Membrane distortion callback.
 *
 * Composes:
 *   1. Custom-viz-only DOM scoping (`getSafeSandboxDomNode`,
 *      `activeElementDistortion`) keyed on `data-plugin-sandbox=<pluginId>`.
 *   2. The shared sandbox callback from `utils/scripts-sandbox`, which blocks
 *      network egress, sanitizes DOM mutations, and blocks dangerous element
 *      creates and event listeners.
 *   3. A `message`-event block (`CUSTOM_VIZ_BLOCKED_EVENT_TYPES` for
 *      `addEventListener`, `ON_MESSAGE_SETTERS` for the `onmessage` property), so a
 *      sandboxed visualization does not receive window `message` events it has no
 *      need for.
 */
export function makeDistortionCallback(pluginId: CustomVizPluginId) {
  const sharedDistortion = makeSandboxDistortionCallback(`plugin ${pluginId}`);
  const pluginNodes = new PluginNodes();

  return function distortionCallback(value: object): object {
    if (isDomNode(value)) {
      return getSafeSandboxDomNode(value, pluginId, pluginNodes);
    }

    if (value === ACTIVE_ELEMENT_GETTER) {
      return activeElementDistortion(pluginId);
    }

    if (value === ADD_EVENT_LISTENER) {
      return addEventListenerDistortion(
        `plugin ${pluginId}`,
        CUSTOM_VIZ_BLOCKED_EVENT_TYPES,
      );
    }

    if (ON_MESSAGE_SETTERS.has(value)) {
      return function blockedOnMessageSetter() {
        throw new Error(`[plugin ${pluginId}] blocked API call: set onmessage`);
      };
    }

    return pluginNodes.distort(value, sharedDistortion(value));
  };
}
