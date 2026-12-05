import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockSettingsState } from "__support__/state";
import MetabaseSettings from "metabase/utils/settings";
import type { EnterpriseSettings, Settings } from "metabase-types/api";
import {
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

/**
 * This function mocks the settings also in MetabaseSettings,
 * without that, you'll get the annoying "Unknown premium feature xxx" warning.
 */
export function mockSettings(
  params: Partial<Settings | EnterpriseSettings> = {},
) {
  const settings = createMockSettings(params);
  const state = createMockSettingsState(settings);

  MetabaseSettings.setAll(settings);

  return state;
}

/**
 * [[mockSettings]] of `params` with remote sync on and read-only when `isReadOnly`, and off otherwise. The remote sync
 * plugin, which reads them, is set up while it's on.
 */
export function mockRemoteSyncSettings(
  isReadOnly: boolean,
  params: Partial<EnterpriseSettings> = {},
) {
  const state = mockSettings({
    ...params,
    "remote-sync-enabled": isReadOnly,
    "remote-sync-type": isReadOnly ? "read-only" : undefined,
    "token-features": createMockTokenFeatures({
      ...params["token-features"],
      remote_sync: isReadOnly,
    }),
  });
  if (isReadOnly) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }
  return state;
}
