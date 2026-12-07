import { PLUGIN_METABASE_CODE } from "metabase/plugins";

export function initializePlugin() {
  PLUGIN_METABASE_CODE.isEnabled = true;
  PLUGIN_METABASE_CODE.settingsPage = () =>
    import("./RdeConnectPage").then(({ RdeConnectPage }) => ({
      Component: RdeConnectPage,
    }));
}
