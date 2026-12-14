import type { VersionInfo } from "metabase-types/api";

export type GetLatestEligibleReleaseNotesOpts = {
  versionInfo: VersionInfo | null | undefined;
  currentVersion: string | undefined;
  lastAcknowledgedVersion: string | null;
  isEmbeddingIframe: boolean;
  isWhiteLabeling: boolean;
};
