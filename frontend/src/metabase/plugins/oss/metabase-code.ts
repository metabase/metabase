import { pluginPlaceholderRoute } from "../components/PluginPlaceholder";
import { definePluginSlot } from "../slot";

export const PLUGIN_METABASE_CODE = definePluginSlot(() => ({
  isEnabled: false,
  settingsPage: pluginPlaceholderRoute,
}));
