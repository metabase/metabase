import type {
  CreateCustomVisualization,
  CustomVisualization,
} from "custom-viz";

import {
  type CustomVizHostStaticProps,
  type CustomVizStaticDefinition,
  PLUGIN_CUSTOM_VIZ,
} from "metabase/plugins/oss/custom-viz";
import MetabaseSettings from "metabase/utils/settings";
import { getCustomVizSettingKeyPrefix } from "metabase/viz-core";
import { hasPremiumFeature } from "metabase-enterprise/settings";
import type {
  CustomVizDisplayType,
  CustomVizPluginId,
  CustomVizPluginRuntime,
} from "metabase-types/api";

import {
  applyDefaultVisualizationProps,
  registerOrReplaceVisualization,
} from "./custom-viz-common";
import { ensureVizApi } from "./custom-viz-globals";
import { brandSettingDefinition } from "./custom-viz-settings";
import { toPluginSeries, toPluginSettings } from "./plugin-view";

type GenericVizDefinition = CustomVisualization<Record<string, unknown>>;

export const customVizRegistry: Map<
  CustomVizDisplayType,
  CustomVizStaticDefinition
> = new Map();

/**
 * The GraalJS context only receives the plugin's identifier and id. The
 * remaining runtime fields drive host-only behavior (asset urls, dev reloads,
 * widget mounts), so the static definition registers with a record carrying
 * just what the definition props read: the id and the display name fallback.
 */
function toStaticPluginRuntime(
  identifier: string,
  pluginId: CustomVizPluginId,
): CustomVizPluginRuntime {
  return {
    id: pluginId,
    identifier,
    display_name: identifier,
    icon: null,
    bundle_url: "",
    warnings: [],
  };
}

function toHostStaticRenderer(
  vizDef: GenericVizDefinition,
  prefix: string,
): CustomVizStaticDefinition["renderStatic"] {
  const { renderStatic } = vizDef;
  if (!renderStatic) {
    return undefined;
  }

  return ({ series, settings, ...props }: CustomVizHostStaticProps) =>
    renderStatic({
      ...props,
      series: toPluginSeries(series, prefix),
      settings: toPluginSettings(settings, prefix),
    });
}

export function registerCustomVizPlugin(
  factory: CreateCustomVisualization<Record<string, unknown>>,
  identifier: string,
  pluginId: CustomVizPluginId,
) {
  ensureVizApi();

  const locale = MetabaseSettings.get("site-locale") ?? "en";
  const vizDef = factory({
    defineSetting(definition) {
      return brandSettingDefinition(definition);
    },
    locale,
  });
  const display: CustomVizDisplayType = `custom:${identifier}`;
  const prefix = getCustomVizSettingKeyPrefix(display);
  // The host only calls renderStatic; the plugin's component stays with the plugin.
  const { StaticVisualizationComponent: _component, ...definition } = vizDef;
  customVizRegistry.set(display, {
    ...definition,
    renderStatic: toHostStaticRenderer(vizDef, prefix),
  });

  // Static rendering never mounts the registered component: the registry entry
  // only carries the definition props (namespaced settings, checkRenderable,
  // sizes) that computing a card's settings reads. A fresh function per
  // registration keeps a re-registered plugin from inheriting stale props.
  const Component = applyDefaultVisualizationProps(() => null, vizDef, {
    identifier: display,
    prefix,
    plugin: toStaticPluginRuntime(identifier, pluginId),
  });
  registerOrReplaceVisualization(Component);
}

export function applyCustomVizStaticOverride() {
  if (hasPremiumFeature("custom-viz")) {
    Object.assign(PLUGIN_CUSTOM_VIZ, {
      customVizRegistry,
      registerCustomVizPlugin,
    });
  }
}
