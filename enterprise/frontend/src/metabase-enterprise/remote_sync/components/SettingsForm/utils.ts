import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { isRootCollection } from "metabase/common/collections/utils";
import type {
  Collection,
  CollectionId,
  CollectionItem,
  EnterpriseSettings,
  GetLibraryCollectionResponse,
  GitSyncMode,
  LibraryCollection,
  RegularCollectionId,
  RemoteSyncType,
  TestRemoteSyncConnectionRequest,
  UpdateRemoteSyncSettingsRequest,
} from "metabase-types/api";

import type { SettingsFormValues } from "../../types";

export function isLibraryCreated(
  library: GetLibraryCollectionResponse | Collection | undefined,
): library is LibraryCollection | Collection {
  return library != null && "id" in library;
}

export function getConnectionRequest(
  values: SettingsFormValues,
): TestRemoteSyncConnectionRequest {
  return {
    "git-sync-url": values.url,
    "git-sync-token": values.token || undefined,
  };
}

export function isSyncableRootCollection(collection: CollectionItem): boolean {
  return collection.personal_owner_id == null;
}

export function getInitialValues(
  settings: EnterpriseSettings,
  collections: CollectionItem[],
): SettingsFormValues {
  return {
    url: settings["git-sync-url"] ?? "",
    token: settings["git-sync-token"] ?? "",
    type: getInitialType(settings),
    branch: settings["git-sync-branch"] ?? "",
    autoImport: settings["git-sync-enabled"]
      ? Boolean(settings["git-sync-auto-import"])
      : true,
    protectMainBranch: Boolean(settings["git-sync-branch-read-only"]),
    collectionIds: Object.fromEntries(
      collections.map((collection) => [
        collection.id,
        Boolean(collection.is_remote_synced),
      ]),
    ),
  };
}

function getInitialType(settings: EnterpriseSettings): RemoteSyncType {
  return match({
    mode: settings["git-sync-mode"],
    isEnabled: settings["git-sync-enabled"],
  })
    .returnType<RemoteSyncType>()
    .with({ mode: "file-system" }, () => "read-only")
    .with({ isEnabled: true }, () => settings["git-sync-type"] ?? "read-write")
    .otherwise(() => "read-write");
}

export function canChangeSyncedCollections(
  syncType: RemoteSyncType,
  protectMainBranch: boolean,
): boolean {
  return syncType === "read-write" && !protectMainBranch;
}

export function getSettingsRequest(
  values: SettingsFormValues,
  collections: CollectionItem[],
  library: GetLibraryCollectionResponse | Collection | undefined,
  mode: GitSyncMode,
): UpdateRemoteSyncSettingsRequest {
  return match(mode)
    .with("git", () => ({
      ...getConnectionRequest(values),
      "git-sync-type": values.type,
      "git-sync-branch": values.branch || null,
      "git-sync-auto-import": values.autoImport,
      "git-sync-branch-read-only":
        values.type === "read-write" && values.protectMainBranch,
      collections: canChangeSyncedCollections(
        values.type,
        values.protectMainBranch,
      )
        ? getCollectionChanges(values, collections, library)
        : null,
    }))
    .with("file-system", () => ({
      "git-sync-url": values.url,
      "git-sync-auto-import": values.autoImport,
    }))
    .exhaustive();
}

function getCollectionChanges(
  values: SettingsFormValues,
  collections: CollectionItem[],
  library: GetLibraryCollectionResponse | Collection | undefined,
): Record<RegularCollectionId, boolean> {
  const changes = collections
    .filter(
      (collection) =>
        (values.collectionIds[collection.id] ?? false) !==
        Boolean(collection.is_remote_synced),
    )
    .map((collection): [RegularCollectionId, boolean] => [
      collection.id,
      values.collectionIds[collection.id] ?? false,
    ]);

  return Object.fromEntries([...changes, ...getLibraryChanges(library)]);
}

function getLibraryChanges(
  library: GetLibraryCollectionResponse | Collection | undefined,
): [RegularCollectionId, boolean][] {
  const isUnsyncedLibrary =
    isLibraryCreated(library) &&
    typeof library.id === "number" &&
    !library.is_remote_synced;

  return isUnsyncedLibrary ? [[library.id, true]] : [];
}

export function getAdvancedDescription(
  values: SettingsFormValues,
  autoImportRate: number | null | undefined,
  mode: GitSyncMode,
): string {
  const branch = values.branch.trim();
  return match({
    mode,
    type: values.type,
    autoImport: values.autoImport,
    branch,
    autoImportRate,
  })
    .with(
      {
        mode: "file-system",
        branch: "",
        autoImport: true,
        autoImportRate: P.number,
      },
      ({ autoImportRate }) =>
        ngettext(
          msgid`Checks the folder for changes every ${autoImportRate} minute.`,
          `Checks the folder for changes every ${autoImportRate} minutes.`,
          autoImportRate,
        ),
    )
    .with(
      { mode: "file-system", branch: "", autoImport: true },
      () => t`Checks the folder for changes regularly.`,
    )
    .with(
      { mode: "file-system", branch: "" },
      () => t`Pulls changes from the folder when you pull them.`,
    )
    .with(
      {
        type: "read-only",
        autoImport: true,
        branch: "",
        autoImportRate: P.nullish,
      },
      () => t`Checks the default branch for changes regularly.`,
    )
    .with(
      { type: "read-only", autoImport: true, autoImportRate: P.nullish },
      () => t`Checks ${branch} for changes regularly.`,
    )
    .with(
      {
        type: "read-only",
        autoImport: true,
        branch: "",
        autoImportRate: P.number,
      },
      ({ autoImportRate }) =>
        ngettext(
          msgid`Checks the default branch for changes every ${autoImportRate} minute.`,
          `Checks the default branch for changes every ${autoImportRate} minutes.`,
          autoImportRate,
        ),
    )
    .with(
      { type: "read-only", autoImport: true, autoImportRate: P.number },
      ({ autoImportRate }) =>
        ngettext(
          msgid`Checks ${branch} for changes every ${autoImportRate} minute.`,
          `Checks ${branch} for changes every ${autoImportRate} minutes.`,
          autoImportRate,
        ),
    )
    .with(
      { type: "read-only", branch: "" },
      () => t`Pulls changes from the default branch when you pull them.`,
    )
    .with(
      { type: "read-only" },
      () => t`Pulls changes from ${branch} when you pull them.`,
    )
    .with(
      { type: "read-write", branch: "" },
      () =>
        t`Pushes and pulls changes on the default branch when you choose to.`,
    )
    .with(
      { type: "read-write" },
      () => t`Pushes and pulls changes on ${branch} when you choose to.`,
    )
    .exhaustive();
}

export function getOfficialCollectionIds(
  officialCollections: Collection[],
): Set<CollectionId> {
  return new Set(officialCollections.map(getTopLevelCollectionId));
}

function getTopLevelCollectionId(collection: Collection): CollectionId {
  const topLevelAncestor = collection.effective_ancestors?.find(
    (ancestor) => !isRootCollection(ancestor),
  );
  return topLevelAncestor?.id ?? collection.id;
}
