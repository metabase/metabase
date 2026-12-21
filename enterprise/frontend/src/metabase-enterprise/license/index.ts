import { PLUGIN_UPSELLS } from "metabase/common/components/upsells";
import { PLUGIN_ADMIN_SETTINGS } from "metabase/plugins";

import { LicenseAndBillingSettings } from "./components/LicenseAndBillingSettings";
import { useUpsellFlow } from "./use-upsell-flow";

PLUGIN_ADMIN_SETTINGS.LicenseAndBillingSettings = LicenseAndBillingSettings;

PLUGIN_UPSELLS.useUpsellFlow = useUpsellFlow;
