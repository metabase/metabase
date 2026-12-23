import type { RegularCollectionId, RemoteSyncType } from "metabase-types/api";

export type SettingsFormValues = {
  url: string;
  token: string;
  type: RemoteSyncType;
  branch: string;
  autoImport: boolean;
  protectMainBranch: boolean;
  markOfficial: boolean;
  syncTransforms: boolean;
  /** Absent without the `custom-viz` token feature, so a save leaves custom visualization sync alone */
  syncCustomViz?: boolean;
  collectionIds: Record<RegularCollectionId, boolean>;
};
