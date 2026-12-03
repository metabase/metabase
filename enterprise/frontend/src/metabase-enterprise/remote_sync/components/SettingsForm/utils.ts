import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import type {
  Collection,
  CollectionItem,
  EnterpriseSettings,
  GetLibraryCollectionResponse,
  LibraryCollection,
  RegularCollectionId,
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
    "remote-sync-url": values.url,
    "remote-sync-token": values.token || undefined,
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
    url: settings["remote-sync-url"] ?? "",
    token: settings["remote-sync-token"] ?? "",
    type: settings["remote-sync-type"] ?? "read-write",
    branch: settings["remote-sync-branch"] ?? "",
    autoImport: settings["remote-sync-enabled"]
      ? Boolean(settings["remote-sync-auto-import"])
      : true,
    protectMainBranch: Boolean(settings["remote-sync-protect-main-branch"]),
    collections: Object.fromEntries(
      collections.map((collection) => [
        collection.id,
        Boolean(collection.is_remote_synced),
      ]),
    ),
  };
}

export function isPullOnly(values: SettingsFormValues): boolean {
  return values.type === "read-only" || values.protectMainBranch;
}

export function hasSyncedCollections(values: SettingsFormValues): boolean {
  return values.type === "read-write" && !values.protectMainBranch;
}

export function getSettingsRequest(
  values: SettingsFormValues,
  collections: CollectionItem[],
  library: GetLibraryCollectionResponse | Collection | undefined,
): UpdateRemoteSyncSettingsRequest {
  return {
    ...getConnectionRequest(values),
    "remote-sync-type": values.type,
    "remote-sync-branch": values.branch || null,
    "remote-sync-auto-import": values.autoImport,
    "remote-sync-protect-main-branch":
      values.type === "read-write" && values.protectMainBranch,
    collections: hasSyncedCollections(values)
      ? getCollectionChanges(values, collections, library)
      : null,
  };
}

function getCollectionChanges(
  values: SettingsFormValues,
  collections: CollectionItem[],
  library: GetLibraryCollectionResponse | Collection | undefined,
): Record<RegularCollectionId, boolean> {
  const changes = collections
    .filter(
      (collection) =>
        (values.collections[collection.id] ?? false) !==
        Boolean(collection.is_remote_synced),
    )
    .map((collection): [RegularCollectionId, boolean] => [
      collection.id,
      values.collections[collection.id] ?? false,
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
): string {
  const branch = values.branch.trim();
  return match({
    isPullOnly: isPullOnly(values),
    autoImport: values.autoImport,
    branch,
    autoImportRate,
  })
    .with(
      {
        isPullOnly: true,
        autoImport: true,
        branch: "",
        autoImportRate: P.nullish,
      },
      () => t`Checks the default branch for changes regularly.`,
    )
    .with(
      { isPullOnly: true, autoImport: true, autoImportRate: P.nullish },
      () => t`Checks ${branch} for changes regularly.`,
    )
    .with(
      {
        isPullOnly: true,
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
      { isPullOnly: true, autoImport: true, autoImportRate: P.number },
      ({ autoImportRate }) =>
        ngettext(
          msgid`Checks ${branch} for changes every ${autoImportRate} minute.`,
          `Checks ${branch} for changes every ${autoImportRate} minutes.`,
          autoImportRate,
        ),
    )
    .with(
      { isPullOnly: true, branch: "" },
      () => t`Pulls changes from the default branch when you pull them.`,
    )
    .with(
      { isPullOnly: true },
      () => t`Pulls changes from ${branch} when you pull them.`,
    )
    .with(
      { isPullOnly: false, branch: "" },
      () =>
        t`Pushes and pulls changes on the default branch when you choose to.`,
    )
    .with(
      { isPullOnly: false },
      () => t`Pushes and pulls changes on ${branch} when you choose to.`,
    )
    .exhaustive();
}
