import { PLUGIN_TENANTS } from "metabase/plugins";
import { useSetting } from "metabase/settings";

/** Whether an admin can give the tenants their own AI settings. */
export function useHasTenantSettings(): boolean {
  const isUsingTenants = useSetting("use-tenants");
  return PLUGIN_TENANTS.isEnabled && isUsingTenants;
}
