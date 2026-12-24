import type { ComponentType } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";

import { definePluginSlot } from "../slot";

const getDefaultPluginAdminSettings = () => ({
  // The origins list is its own card on the hub's Security tab, below the
  // methods card, so it is registered separately from the settings card.
  InteractiveEmbeddingAuthorizedOriginsWidget: null,
  LicenseAndBillingSettings: PluginPlaceholder,
});

export const PLUGIN_ADMIN_SETTINGS: {
  InteractiveEmbeddingAuthorizedOriginsWidget: ComponentType | null;
  LicenseAndBillingSettings: ComponentType;
} = definePluginSlot(getDefaultPluginAdminSettings);
