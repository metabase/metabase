import type { ComponentType } from "react";

import {
  type UpsellFlow,
  type UpsellFlowOpts,
  useDefaultUpsellFlow,
} from "metabase/common/hooks/use-upgrade-url/use-upgrade-url";
import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";

import { definePluginSlot } from "../slot";

const getDefaultPluginAdminSettings = () => ({
  // The origins list is its own card on the hub's Security tab, below the
  // methods card, so it is registered separately from the settings card.
  InteractiveEmbeddingAuthorizedOriginsWidget: null,
  LicenseAndBillingSettings: PluginPlaceholder,
  useUpsellFlow: useDefaultUpsellFlow,
});

export const PLUGIN_ADMIN_SETTINGS: {
  InteractiveEmbeddingAuthorizedOriginsWidget: ComponentType | null;
  LicenseAndBillingSettings: ComponentType;
  useUpsellFlow: (opts: UpsellFlowOpts) => UpsellFlow;
} = definePluginSlot(getDefaultPluginAdminSettings);
