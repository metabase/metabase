import type { TestRemoteSyncConnectionRequest } from "metabase-types/api";

import type { SettingsFormValues } from "../../../types";

export function getConnectionRequest(
  values: SettingsFormValues,
): TestRemoteSyncConnectionRequest {
  return {
    "remote-sync-url": values.url,
    "remote-sync-token": values.token || undefined,
  };
}
