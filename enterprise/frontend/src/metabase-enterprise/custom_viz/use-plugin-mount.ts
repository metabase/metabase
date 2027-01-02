import type { WidgetMountHandle } from "custom-viz";
import { useEffect, useRef } from "react";
import { useUnmount } from "react-use";
import { t } from "ttag";

import type { CustomVizPluginRuntime } from "metabase-types/api";

import { getCustomVizPluginWarningMessage } from "./components/warning-messages";

type PerformMount<P> = (container: Element, props: P) => WidgetMountHandle<P>;

/**
 * Mounts a plugin inside the element that gets the returned ref. The plugin
 * gets a child element of its own: React keeps properties on the elements it
 * renders that lead to the host's whole tree, guest token included.
 */
export function usePluginMount<P>(
  performMount: PerformMount<P>,
  props: P,
  plugin: CustomVizPluginRuntime,
) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const pluginElementRef = useRef<HTMLDivElement | null>(null);
  const widgetMountRef = useRef<WidgetMountHandle<P> | null>(null);

  useEffect(() => {
    if (!containerRef.current) {
      return;
    }
    try {
      if (!widgetMountRef.current) {
        pluginElementRef.current ??= appendPluginElement(
          containerRef.current,
          plugin,
        );
        widgetMountRef.current = performMount(pluginElementRef.current, props);
      } else {
        widgetMountRef.current.update(props);
      }
    } catch (error) {
      console.error(
        t`Failed to render plugin "${plugin.display_name}":`,
        error,
      );
      if (plugin.warnings.length > 0) {
        console.error(
          t`The plugin has version warnings that may explain the failure:`,
          plugin.warnings.map(getCustomVizPluginWarningMessage).join(" "),
        );
      }
      throw error;
    }
  }, [performMount, props, plugin]);

  useUnmount(() => {
    widgetMountRef.current?.unmount();
    widgetMountRef.current = null;
    pluginElementRef.current?.remove();
    pluginElementRef.current = null;
  });

  return containerRef;
}

function appendPluginElement(
  container: HTMLDivElement,
  plugin: CustomVizPluginRuntime,
) {
  const element = document.createElement("div");
  element.setAttribute("data-plugin-sandbox", String(plugin.id));
  element.style.width = "100%";
  element.style.height = "100%";
  container.append(element);
  return element;
}
