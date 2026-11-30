import { t } from "ttag";

import { PLUGIN_APPLICATION_PERMISSIONS } from "metabase/plugins";
import { Route } from "metabase/router";
import { hasPremiumFeature } from "metabase-enterprise/settings";

import { PreviewAccessPage } from "./components/PreviewAccessPage";

/**
 * Registers after the Application permissions plugin, so that Preview access is
 * the last tab and its route follows that plugin's routes. Any path under
 * `preview-access` shows the page with nobody picked.
 */
export function initializePlugin() {
  if (hasPremiumFeature("advanced_permissions")) {
    PLUGIN_APPLICATION_PERMISSIONS.tabs = [
      // The OSS plugin types `tabs` as `any`, so spreading it needs its real type.
      ...(PLUGIN_APPLICATION_PERMISSIONS.tabs as {
        name: string;
        value: string;
      }[]),
      { name: t`Preview access`, value: "preview-access" },
    ];

    const getApplicationRoutes = PLUGIN_APPLICATION_PERMISSIONS.getRoutes;
    PLUGIN_APPLICATION_PERMISSIONS.getRoutes = () => (
      <>
        {getApplicationRoutes()}
        <Route path="preview-access/*" element={<PreviewAccessPage />} />
      </>
    );
  }
}
