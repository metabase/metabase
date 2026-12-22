import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import type {
  CollectionItem,
  EnterpriseSettings,
  GitSyncMode,
  RegularCollectionId,
  RemoteSyncType,
  TestRemoteSyncConnectionRequest,
  UpdateRemoteSyncSettingsRequest,
} from "metabase-types/api";

import type { SettingsFormValues } from "../../types";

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
  { hasBundledCustomViz }: { hasBundledCustomViz: boolean },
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
    markOfficial: settings["git-sync-enabled"]
      ? Boolean(settings["git-sync-mark-official"])
      : true,
    syncTransforms: settings["git-sync-enabled"]
      ? Boolean(settings["git-sync-transforms"])
      : true,
    syncCustomViz: getInitialSyncCustomViz(settings, hasBundledCustomViz),
    collectionIds: Object.fromEntries(
      collections.map((collection) => [
        collection.id,
        Boolean(collection.is_remote_synced) ||
          (!settings["git-sync-enabled"] && collection.type === "library"),
      ]),
    ),
  };
}

function getInitialType(settings: EnterpriseSettings): RemoteSyncType {
  return match(settings["git-sync-mode"])
    .returnType<RemoteSyncType>()
    .with("folder", () => "read-only")
    .otherwise(() => settings["git-sync-type"] ?? "read-only");
}

function getInitialSyncCustomViz(
  settings: EnterpriseSettings,
  hasBundledCustomViz: boolean,
): boolean | undefined {
  if (!settings["token-features"]["custom-viz-available"]) {
    return undefined;
  }
  if (settings["git-sync-enabled"]) {
    return Boolean(settings["git-sync-custom-viz"]);
  }
  // A new setup starts it off when plugins with a stored bundle exist: syncing
  // them before they're pushed would let a forced pull delete them.
  return !hasBundledCustomViz;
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
      "git-sync-mark-official": values.markOfficial,
      ...getSyncedContentRequest(values, collections),
    }))
    .with("folder", () => ({
      "git-sync-url": values.url,
      "git-sync-auto-import": values.autoImport,
      "git-sync-mark-official": values.markOfficial,
    }))
    .exhaustive();
}

function getSyncedContentRequest(
  values: SettingsFormValues,
  collections: CollectionItem[],
): UpdateRemoteSyncSettingsRequest {
  if (!canChangeSyncedCollections(values.type, values.protectMainBranch)) {
    return { collections: null };
  }

  return {
    "git-sync-transforms": values.syncTransforms,
    "git-sync-custom-viz": values.syncCustomViz,
    collections: getCollectionChanges(values, collections),
  };
}

function getCollectionChanges(
  values: SettingsFormValues,
  collections: CollectionItem[],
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

  return Object.fromEntries(changes);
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
        mode: "folder",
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
      { mode: "folder", autoImport: true },
      () => t`Checks the folder for changes regularly.`,
    )
    .with(
      { mode: "folder" },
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
