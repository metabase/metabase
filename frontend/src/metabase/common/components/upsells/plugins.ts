import { definePluginSlot } from "metabase/plugins";

import { useDefaultUpsellFlow } from "./use-default-upsell-flow";

export const PLUGIN_UPSELLS = definePluginSlot(() => ({
  useUpsellFlow: useDefaultUpsellFlow,
}));
