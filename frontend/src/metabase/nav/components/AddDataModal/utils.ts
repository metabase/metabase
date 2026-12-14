import { t } from "ttag";

import type { Database } from "metabase-types/api";

export function getCanUploadToDatabase(
  databases: Database[] | undefined,
): boolean {
  return databases?.some((database) => database.can_upload) ?? false;
}

/**
 * Shared by the CSV and Sheets panels: the instance is entitled to storage (the
 * `attached_dwh` token is present) but the DWH database has not shown up yet —
 * either it is still provisioning, or the token runs ahead of the data. A reload
 * re-fetches the databases list, so pointing at a refresh is the honest hint.
 */
export function getStorageNotProvisionedSubtitle() {
  return t`You don't have storage provisioned yet. Refresh this page after 1-2 minutes.`;
}
