import type { CardId } from "./card";
import type { RegularCollectionId } from "./collection";
import type { DashboardId } from "./dashboard";
import type { DatabaseId } from "./database";
import type { GroupId } from "./group";
import type { PaginationRequest } from "./pagination";
import type { TableId } from "./table";
import type { UserId } from "./user";

export type PermissionPreviewId = number;

export type ListPreviewableUsersRequest = {
  tenancy: "internal" | "external";
  query?: string;
} & PaginationRequest;

export type StartPermissionPreviewRequest =
  | { user_id: UserId }
  | { group_id: GroupId; attributes?: Record<string, string> };

export type PermissionPreviewSession = {
  id: PermissionPreviewId;
  token: string;
  expires_at: string;
  /** The person the preview runs as: the picked user, or the group's stand-in */
  user_id: UserId;
};

export type PermissionDebugAction =
  | "card/read"
  | "card/query"
  | "card/download-data"
  | "dashboard/read"
  | "dashboard/query"
  | "collection/read";

export type PermissionDebugRequest = {
  user_id: UserId;
  /** The group preview whose attribute values apply */
  preview_id?: PermissionPreviewId;
  model_id: CardId | DashboardId | RegularCollectionId;
  action_type: PermissionDebugAction;
};

export type PermissionDebugDecision =
  | "allow"
  | "denied"
  | "limited"
  /** What's set can't say whether the query runs */
  | "undecided";

export type PermissionDebugGroupValue = {
  "group-id": GroupId;
  "group-name": string;
  value: string;
  "applies?": boolean;
};

export type PermissionDebugCollection = {
  "collection-id": number | null;
  name: string;
  "personal?": boolean;
  value: "curate" | "view" | "none";
  "by-rule": boolean;
  groups: PermissionDebugGroupValue[];
};

export type PermissionDebugTablePermission = {
  value: string;
  groups: PermissionDebugGroupValue[];
};

export type PermissionDebugSandbox = {
  "sandbox-id": number;
  "table-id": TableId;
  "group-id": GroupId;
  "group-name": string;
  "enforced?": boolean;
  "columns-limited?": boolean;
  filters: {
    attribute: string;
    value: string | null;
    column: string;
    "missing?": boolean;
  }[];
};

export type PermissionDebugTable = {
  "table-id": TableId;
  "db-id": DatabaseId;
  "db-name": string;
  schema: string | null;
  name: string;
  "view-data": PermissionDebugTablePermission;
  "create-queries": PermissionDebugTablePermission;
  "download-results": PermissionDebugTablePermission;
  sandboxes: PermissionDebugSandbox[];
};

export type PermissionDebugImpersonation = {
  "db-id": DatabaseId;
  "db-name": string;
  "group-id": GroupId;
  "group-name": string;
  attribute: string;
  value: string | null;
  "missing?": boolean;
  "enforced?": boolean;
};

export type PermissionDebugRoute = {
  "db-id": DatabaseId;
  "db-name": string;
  attribute: string;
  value: string | null;
  status: "routed" | "router" | "missing-value" | "no-destination";
  "destination-id": DatabaseId | null;
  "destination-name": string | null;
};

export type PermissionDebugSqlDownloadGroup = {
  "group-id": GroupId;
  "group-name": string;
  /** The group's lowest Download results level on any table of the database */
  value: string;
  /** A table with that level, or null when every table has it */
  "limiting-table": string | null;
};

/** What an export gets, under the query builder's rule or the SQL one */
export type PermissionDebugDownload =
  | { kind: "query-builder"; value: string }
  | { kind: "sql"; value: string; groups: PermissionDebugSqlDownloadGroup[] };

/** What exporting a dashboard's cards gets */
export type PermissionDebugDownloads = {
  /** The cards the query builder's rule covers */
  cards: {
    "card-id": CardId;
    name: string;
    value: string;
    "table-ids": TableId[];
  }[];
  /** The SQL cards, per database; `cards` counts them */
  databases: {
    "db-id": DatabaseId;
    cards: number;
    value: string;
    groups: PermissionDebugSqlDownloadGroup[];
  }[];
};

export type PermissionDebugReasons = {
  collection?: PermissionDebugCollection;
  /** A query check only: the questions whose query uses SQL */
  "sql-cards"?: { "card-id": CardId; name: string; "db-id": DatabaseId }[];
  tables?: PermissionDebugTable[];
  impersonations?: PermissionDebugImpersonation[];
  routes?: PermissionDebugRoute[];
  /** A download check of a question only */
  download?: PermissionDebugDownload;
  /** A run check of a dashboard only */
  downloads?: PermissionDebugDownloads;
};

export type PermissionDebugAnswer = {
  decision: PermissionDebugDecision;
  segment: ("sandboxed" | "impersonated" | "routed")[];
  reasons: PermissionDebugReasons;
  /** A dashboard's query check counts its cards */
  data: { "cards-total"?: number; "cards-blocked"?: number };
};
