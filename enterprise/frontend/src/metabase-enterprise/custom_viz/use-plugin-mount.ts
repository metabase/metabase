import type { WidgetMountHandle } from "custom-viz";
import { useEffect, useRef } from "react";
import { useUnmount } from "react-use";
import { t } from "ttag";

import type { CustomVizPluginRuntime } from "metabase-types/api";

import { getCustomVizPluginWarningMessage } from "./components/warning-messages";

type PerformMount<P> = (container: Element, props: P) => WidgetMountHandle<P>;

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
  // React keeps data about the host page on the elements it renders. An element
  // of its own prevents that data from leaking to the plugin.
  const element = document.createElement("div");
  // The sandbox replaces every element on the page outside this mark with an
  // empty one, so without it the plugin couldn't draw in its own element.
  element.setAttribute("data-plugin-sandbox", String(plugin.id));
  element.style.width = "100%";
  element.style.height = "100%";
  container.append(element);
  return element;
}
