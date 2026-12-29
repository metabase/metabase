import { makeSandboxDistortionCallback } from "metabase/utils/scripts-sandbox";
import type { CustomVizPluginId } from "metabase-types/api";

import {
  ACTIVE_ELEMENT_GETTER,
  activeElementDistortion,
  getSafeSandboxDomNode,
  isDomNode,
} from "./distortions-dom-read";
import { guardDocumentMember } from "./distortions-document-guard";

/**
 * Custom-viz Near Membrane distortion callback.
 *
 * Composes:
 *   1. Custom-viz-only DOM scoping (`getSafeSandboxDomNode`,
 *      `activeElementDistortion`) keyed on `data-plugin-sandbox=<pluginId>`.
 *   2. The shared sandbox callback from `utils/scripts-sandbox`, which blocks
 *      network egress, sanitizes DOM mutations, and blocks dangerous element
 *      creates and event listeners.
 */
export function makeDistortionCallback(pluginId: CustomVizPluginId) {
  const sharedDistortion = makeSandboxDistortionCallback(`plugin ${pluginId}`);

  return function distortionCallback(value: object): object {
    if (isDomNode(value)) {
      return getSafeSandboxDomNode(value, pluginId);
    }

    if (value === ACTIVE_ELEMENT_GETTER) {
      return activeElementDistortion(pluginId);
    }

    const blockedDocumentMethod = guardDocumentMember(value, pluginId);
    if (blockedDocumentMethod) {
      return blockedDocumentMethod;
    }

    return sharedDistortion(value);
  };
}
