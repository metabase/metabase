import type {
  Card,
  CardId,
  CardType,
  CollectionId,
  Database,
  DatabaseId,
  DatasetQuery,
  NativeQuerySnippetId,
  SchemaName,
  TableId,
} from "metabase-types/api";

import type { GroupId } from "./group";
import type { ParameterTarget } from "./parameters";
import type { UserAttributeKey } from "./user";

export enum DataPermission {
  VIEW_DATA = "view-data",
  CREATE_QUERIES = "create-queries",
  DOWNLOAD = "download",
  DATA_MODEL = "data-model",
  DETAILS = "details",
  TRANSFORMS = "transforms",
  COLLECTIONS = "collections",
}

export enum DataPermissionType {
  ACCESS = "access",
  NATIVE = "native",
  DETAILS = "details",
  DOWNLOAD = "download",
  DATA_MODEL = "data-model",
  TRANSFORMS = "transforms",
  COLLECTIONS = "collections",
}

export enum DataPermissionValue {
  BLOCKED = "blocked",
  CONTROLLED = "controlled",
  IMPERSONATED = "impersonated",
  LEGACY_NO_SELF_SERVICE = "legacy-no-self-service",
  NO = "no",
  QUERY_BUILDER = "query-builder",
  QUERY_BUILDER_AND_NATIVE = "query-builder-and-native",
  SANDBOXED = "sandboxed",
  UNRESTRICTED = "unrestricted",
  // download specific values
  NONE = "none",
  LIMITED = "limited",
  FULL = "full",
  // details specific values
  YES = "yes",
  // data model specific values
  ALL = "all",
  //collections
  WRITE = "write",
  READ = "read",
  //NONE = "none", //shared with download above
}

export type PermissionsGraph = {
  groups: GroupsPermissions;
  revision: number;
};

// The `groups`/`revision` pair is always present; advanced-permissions plugins
// (sandboxing, impersonation, …) append their own top-level keys, hence the
// open index signature.
export type UpdatePermissionsGraphRequest = {
  groups: GroupsPermissions;
  revision: number;
  [key: string]: unknown;
};

export type GroupsPermissions = {
  [key: GroupId | string]: GroupPermissions;
};

export type GroupPermissions = {
  [key: DatabaseId]: DatabasePermissions;
};

export type DownloadPermission =
  | DataPermissionValue.FULL
  | DataPermissionValue.LIMITED
  | DataPermissionValue.NONE;

export type DownloadAccessPermission = {
  native?: DownloadSchemasPermission;
  schemas: DownloadSchemasPermission;
};

export type DetailsPermission =
  | DataPermissionValue.NO
  | DataPermissionValue.YES;

export type DownloadSchemasPermission =
  | DownloadPermission
  | { [key: SchemaName]: DownloadTablePermission };

export type DownloadTablePermission =
  | DownloadPermission
  | { [key: TableId]: DownloadPermission };

export type TransformsPermission =
  | DataPermissionValue.NO
  | DataPermissionValue.YES;

export type DatabasePermissions = {
  [DataPermission.VIEW_DATA]: SchemasPermissions;
  [DataPermission.CREATE_QUERIES]?: NativePermissions;
  [DataPermission.DATA_MODEL]?: DataModelPermissions;
  [DataPermission.DOWNLOAD]?: DownloadAccessPermission;
  [DataPermission.DETAILS]?: DetailsPermission;
  [DataPermission.TRANSFORMS]?: TransformsPermission;
};

export type DataModelPermissions = {
  schemas: SchemasPermissions;
};

export type DatabaseAccessPermissions = {
  native?: NativePermissions;
  schemas: SchemasPermissions;
};

export type NativePermissions =
  | NativePermissionValues
  | { [key: SchemaName]: { [key: TableId]: NativePermissionValues } };

export type NativePermissionValues =
  | DataPermissionValue.QUERY_BUILDER_AND_NATIVE
  | DataPermissionValue.QUERY_BUILDER
  | DataPermissionValue.NO
  | undefined;

export type SchemasPermissions =
  | DataPermissionValue.UNRESTRICTED
  | DataPermissionValue.NO
  | DataPermissionValue.LEGACY_NO_SELF_SERVICE
  | DataPermissionValue.BLOCKED
  | DataPermissionValue.IMPERSONATED
  | {
      [key: SchemaName]: TablesPermissions;
    };

export type TablesPermissions =
  | DataPermissionValue.UNRESTRICTED
  | DataPermissionValue.LEGACY_NO_SELF_SERVICE
  | DataPermissionValue.BLOCKED
  | {
      [key: TableId]: FieldsPermissions;
    };

export type FieldsPermissions =
  | DataPermissionValue.UNRESTRICTED
  | DataPermissionValue.LEGACY_NO_SELF_SERVICE
  | DataPermissionValue.SANDBOXED
  | DataPermissionValue.BLOCKED;

export type UpdateCollectionPermissionsGraphRequest = {
  namespace?: string | null;
  revision: number;
  groups: CollectionPermissions;
};

export type CollectionPermissionsGraph = {
  groups: CollectionPermissions;
  revision: number;
};

export type CollectionPermissions = {
  [key: GroupId | string]: Partial<Record<CollectionId, CollectionPermission>>;
};

export type CollectionPermission = "write" | "read" | "none";

/** How a snapshot stands to its source question: `archived` and `deleted` say that the source question is. */
export type SandboxSnapshotState =
  | "current"
  | "changed"
  | "archived"
  | "deleted";

/** A question a sandbox owns: its top sandbox question, or a copy of a saved question that the top question reads. */
export type SandboxQuestion = {
  id: CardId;
  name: string;
  type: CardType;
  source_question_id: CardId | null;
  copied_at: string;
  query: DatasetQuery | null;
  /** The sandbox questions this one reads directly. */
  question_ids: CardId[];
  /** Only in the read of a single sandbox, and there `null` for the top sandbox question. */
  state?: SandboxSnapshotState | null;
  /** Why the source question of a `changed` snapshot cannot be copied now. */
  reread_error?: { error_code: string; message: string };
};

export type GroupTableAccessPolicy = {
  id: number;
  group_id: number;
  table_id: number;
  attribute_remappings: {
    [key: UserAttributeKey]: ParameterTarget;
  };
  permission_id: number | null;
  /** The top sandbox question first, then each question it reads at any depth. Empty for an attribute-only sandbox. */
  questions: SandboxQuestion[];
  /**
   * Set when the upgrade could not copy the question this sandbox used. The sandbox then has no query and denies its
   * group the table until a write sets a query (including a `null` query for a column filter).
   */
  upgrade_failure: { reason: SandboxUpgradeFailureReason } | null;
};

export type SandboxSourceQuestion = Pick<Card, "id" | "name">;

type SandboxUpgradeFailureDetails =
  | { reason: "missing-question"; card_id: CardId }
  | { reason: "circular-reference"; card_ids: CardId[] }
  | {
      reason: "missing-snippet";
      tag_name: string;
      snippet_id?: NativeQuerySnippetId;
    }
  | {
      reason: "circular-snippet";
      tag_name: string;
      snippet_id: NativeQuerySnippetId;
    }
  | { reason: "undefined-card-tag"; tag_name: string }
  | {
      reason:
        | "malformed-template"
        | "snippet-changes-template"
        | "invalid-segment-or-measure"
        | "column-types-mismatch"
        | "other-database"
        | "unexpected-error";
    };

export type SandboxUpgradeFailure = SandboxUpgradeFailureDetails & {
  message: string;
  /** The question the sandbox used before the upgrade; `null` once it is deleted. */
  source_question: SandboxSourceQuestion | null;
};

export type SandboxUpgradeFailureReason = SandboxUpgradeFailure["reason"];

export type GroupTableAccessPolicyWrite = Pick<
  GroupTableAccessPolicy,
  "group_id" | "table_id"
> & {
  id?: number;
  /** Left out, the stored remappings stay. */
  attribute_remappings?: GroupTableAccessPolicy["attribute_remappings"];
  /**
   * The query of the top sandbox question. Left out, the stored query stays; `null` makes the sandbox
   * attribute-only.
   */
  query?: DatasetQuery | null;
  /** The saved question `query` was copied from. Left out, the stored value stays. */
  source_question_id?: CardId | null;
};

export type CopySandboxQuestionsRequest = {
  card_ids: CardId[];
  /** The sandbox questions of the draft, reused in place of copies of their originals. */
  snapshot_ids?: CardId[];
};

export type TranslateSandboxQueryRequest = {
  query: DatasetQuery;
  /** The sandbox questions the draft holds besides those `query` reads. */
  snapshot_ids: CardId[];
  to: "originals" | "snapshots";
};

/** A snapshot as the editor shows it: under the id and name of its original. */
export type SandboxShownCard = Pick<
  Card,
  | "id"
  | "name"
  | "type"
  | "display"
  | "database_id"
  | "result_metadata"
  | "dataset_query"
> & {
  /** `null` for a native query. */
  table_id?: TableId | null;
};

export type TranslateSandboxQueryResponse = {
  query: DatasetQuery;
  /** With `to: "originals"`: each snapshot the query reads, shown under its original's id. */
  cards?: SandboxShownCard[];
};

export type CopySandboxQuestionsResponse = {
  /** The copies, those of `card_ids` first. */
  questions: SandboxQuestion[];
  /** The id of the copy of each original, by the original's id. */
  copy_ids: Record<string, CardId>;
};

export type RereadSandboxSnapshotsRequest = {
  /** The draft query of a top sandbox question. */
  query: DatasetQuery;
  /** The snapshots `query` reads whose source questions to copy again. */
  snapshot_ids: CardId[];
};

export type RereadSandboxSnapshotsResponse = {
  /** The new copies. */
  questions: SandboxQuestion[];
  /** The draft query, reading the new copies. */
  query: DatasetQuery;
  /** The id of the replacement of each replaced snapshot, by the replaced snapshot's id. */
  replacements: Record<string, CardId>;
  /** The ids of the copies the returned query reads of questions the draft query read through no snapshot. */
  added: CardId[];
  /** The ids of the snapshots the draft query read whose originals the returned query does not. */
  dropped: CardId[];
};

export type Impersonation = {
  db_id: DatabaseId;
  group_id: GroupId;
  attribute: UserAttributeKey;
};

export type DataSegregationStrategy =
  | "row-column-level-security"
  | "connection-impersonation"
  | "database-routing";

export type DatabaseEntityId = {
  databaseId: number;
};

export type SchemaEntityId = DatabaseEntityId & {
  schemaName: string | undefined;
};

export type TableEntityId = SchemaEntityId & {
  tableId: number;
};

export type PermissionEntityId = DatabaseEntityId &
  Partial<Omit<TableEntityId, "databaseId">>;

export type EntityWithGroupId = PermissionEntityId & { groupId: number };

/**
 * A database as the permissions tree sees it: the API database, with `tables`
 * from `GET /api/database/:id/metadata` and `router_user_attribute` from
 * `GET /api/database`. Neither endpoint returns both.
 */
export type PermissionsDatabase = Database;

export type PermissionSubject = "schemas" | "tables" | "fields";

export type SpecialGroupType = "admin" | "analyst" | "external" | null;
