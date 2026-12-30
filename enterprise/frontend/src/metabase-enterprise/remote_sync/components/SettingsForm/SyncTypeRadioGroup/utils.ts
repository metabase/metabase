import type { EnterpriseSettings, RemoteSyncType } from "metabase-types/api";

export type GetHasOverwriteWarningOpts = {
  type: RemoteSyncType;
  savedType: EnterpriseSettings["git-sync-type"];
  isEnabled: EnterpriseSettings["git-sync-enabled"];
  hasSyncedContent: boolean;
};

export function getHasOverwriteWarning({
  type,
  savedType,
  isEnabled,
  hasSyncedContent,
}: GetHasOverwriteWarningOpts): boolean {
  return (
    hasSyncedContent &&
    type === "read-only" &&
    (!isEnabled || savedType !== "read-only")
  );
}
