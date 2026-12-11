import type { RegularCollectionId, RemoteSyncType } from "metabase-types/api";

export type SettingsFormValues = {
  url: string;
  token: string;
  type: RemoteSyncType;
  branch: string;
  autoImport: boolean;
  protectMainBranch: boolean;
  collections: Record<RegularCollectionId, boolean>;
};
