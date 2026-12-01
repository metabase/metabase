import type {
  Collection,
  CollectionId,
  CollectionItem,
  EnterpriseSettings,
  RegularCollectionId,
  UpdateRemoteSyncSettingsRequest,
} from "metabase-types/api";

import type { SettingsFormValues, SyncableCollection } from "../../types";

type CollectionLike = {
  id: CollectionId;
  name: string;
  is_remote_synced?: boolean;
};

export function toSyncableCollections(
  collections: CollectionLike[],
): SyncableCollection[] {
  return collections.flatMap(({ id, name, is_remote_synced }) =>
    typeof id === "number"
      ? [{ id, name, isRemoteSynced: Boolean(is_remote_synced) }]
      : [],
  );
}

export function getInitialValues(
  settings: EnterpriseSettings,
  collections: SyncableCollection[],
): SettingsFormValues {
  return {
    url: settings["remote-sync-url"] ?? "",
    token: settings["remote-sync-token"] ?? "",
    type: settings["remote-sync-type"] ?? "read-write",
    branch: settings["remote-sync-branch"] ?? "",
    autoImport: Boolean(settings["remote-sync-auto-import"]),
    collections: Object.fromEntries(
      collections.map((collection) => [
        collection.id,
        collection.isRemoteSynced,
      ]),
    ),
  };
}

export function getSettingsRequest(
  values: SettingsFormValues,
  collections: SyncableCollection[],
  library: Collection | CollectionItem | null,
): UpdateRemoteSyncSettingsRequest {
  return {
    "remote-sync-url": values.url,
    "remote-sync-token": values.token || undefined,
    "remote-sync-type": values.type,
    "remote-sync-branch": values.branch || null,
    "remote-sync-auto-import": values.autoImport,
    collections:
      values.type === "read-write"
        ? getCollectionChanges(values, collections, library)
        : null,
  };
}

function getCollectionChanges(
  values: SettingsFormValues,
  collections: SyncableCollection[],
  library: Collection | CollectionItem | null,
): Record<RegularCollectionId, boolean> {
  const changes = collections
    .filter(
      (collection) =>
        (values.collections[collection.id] ?? false) !==
        collection.isRemoteSynced,
    )
    .map((collection) => [
      collection.id,
      values.collections[collection.id] ?? false,
    ]);

  return Object.fromEntries([...changes, ...getLibraryChanges(library)]);
}

function getLibraryChanges(
  library: Collection | CollectionItem | null,
): [RegularCollectionId, boolean][] {
  const isUnsyncedLibrary =
    library != null &&
    typeof library.id === "number" &&
    !library.is_remote_synced;

  return isUnsyncedLibrary ? [[library.id, true]] : [];
}
