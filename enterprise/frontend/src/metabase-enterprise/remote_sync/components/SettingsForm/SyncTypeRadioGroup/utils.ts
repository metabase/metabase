import type { EnterpriseSettings, RemoteSyncType } from "metabase-types/api";

export type ShouldShowOverwriteWarningOpts = {
  type: RemoteSyncType;
  savedType: EnterpriseSettings["git-sync-type"];
  isEnabled: EnterpriseSettings["git-sync-enabled"];
  hasSyncedContent: boolean;
};

export function shouldShowOverwriteWarning({
  type,
  savedType,
  isEnabled,
  hasSyncedContent,
}: ShouldShowOverwriteWarningOpts): boolean {
  return (
    hasSyncedContent &&
    type === "read-only" &&
    (!isEnabled || savedType !== "read-only")
  );
}
