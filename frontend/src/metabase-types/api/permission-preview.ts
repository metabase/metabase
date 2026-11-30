import type { CardId } from "./card";
import type { DatabaseId } from "./database";
import type { GroupId } from "./group";
import type { TableId } from "./table";
import type { UserId } from "./user";

export type PermissionPreviewId = number;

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
  | "card/download-data";

export type PermissionDebugRequest = {
  user_id: UserId;
  model_id: CardId;
  action_type: PermissionDebugAction;
};

export type PermissionDebugDecision = "allow" | "denied" | "limited";

export type PermissionDebugOutcome =
  | "allowed"
  | "reshaped"
  | "limited"
  | "denied"
  | "broken";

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

/** Why the query can't run */
export type PermissionDebugProblem =
  | { type: "missing-attribute"; attribute: string; "table-id": TableId }
  | { type: "missing-attribute"; attribute: string; "db-id": DatabaseId }
  | {
      type: "conflicting-sandboxes";
      "table-id": TableId;
      "group-ids": GroupId[];
    }
  | {
      type: "sandbox-and-impersonation";
      "db-id": DatabaseId;
      "sandbox-group-names": string[];
      "impersonation-group-names": string[];
    }
  | {
      type: "routing-missing-value" | "routing-no-destination";
      attribute: string;
      "db-id": DatabaseId;
    }
  | { type: "query-error"; "db-id": DatabaseId; message: string };

export type PermissionDebugReasons = {
  collection?: PermissionDebugCollection;
  /** A query check only: the question, when its query uses SQL */
  "sql-cards"?: { "card-id": CardId; name: string; "db-id": DatabaseId }[];
  tables?: PermissionDebugTable[];
  impersonations?: PermissionDebugImpersonation[];
  routes?: PermissionDebugRoute[];
  problems?: PermissionDebugProblem[];
};

export type PermissionDebugAnswer = {
  decision: PermissionDebugDecision;
  outcome: PermissionDebugOutcome;
  segment: ("sandboxed" | "impersonated" | "routed")[];
  reasons: PermissionDebugReasons;
};
