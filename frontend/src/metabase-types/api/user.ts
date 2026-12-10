import type { CollectionId } from "./collection";
import type {
  ContentDiagnosticsDuplicatedUserParams,
  ContentDiagnosticsImbalancedUserParams,
  ContentDiagnosticsSlowUserParams,
  ContentDiagnosticsStaleUserParams,
} from "./content-diagnostics";
import type { DashboardId } from "./dashboard";
import type { DatabaseId } from "./database";
import type { DependencyDiagnosticsUserParams } from "./dependencies";
import type { ExportFormat, TableExportFormat } from "./export-format";
import type { PaginationRequest, PaginationResponse } from "./pagination";
import type { RemoteSyncWorktree } from "./remote-sync";
import type { SchemaName, TableId } from "./table";

export type UserId = number;
export type UserAttributeKey = string;
export type UserAttributeValue = string;
export type UserAttributeMap = Record<UserAttributeKey, UserAttributeValue>;

export type UserAttributeSource = "system" | "tenant" | "jwt" | "user";

type StructuredAttributeBase = {
  frozen: boolean;
  source: UserAttributeSource;
  value: UserAttributeValue;
};

export type StructuredUserAttribute = StructuredAttributeBase & {
  original?: StructuredAttributeBase; // this allows us to revert to a previous value
};

export type StructuredUserAttributes = Record<
  UserAttributeKey,
  StructuredUserAttribute
>;

export interface BaseUser {
  id: UserId;
  first_name: string | null;
  last_name: string | null;
  common_name: string;
  email: string;
  locale: string | null;
  is_active: boolean;
  is_qbnewb: boolean;
  is_superuser: boolean;
  is_data_analyst: boolean;

  date_joined: string;
  last_login: string;
  first_login: string;
  updated_at: string;
  tenant_id: number | null;
  worktree?: RemoteSyncWorktree | null;
}

export interface UserPermissions {
  can_create_queries?: boolean;
  can_create_native_queries?: boolean;
  can_access_transforms?: boolean;
  can_create_transforms?: boolean;
  can_create_transform_collections?: boolean;
  can_create_transform_jobs?: boolean;
  can_create_transform_tags?: boolean;
  can_create_python_libraries?: boolean;
  is_group_manager?: boolean;
  is_data_analyst?: boolean;
  can_access_data_model?: boolean;
  can_access_db_details?: boolean;
  can_access_monitoring?: boolean;
  can_access_setting?: boolean;
  can_access_subscription?: boolean;
}

export interface User extends BaseUser {
  attributes: UserAttributeMap | null;
  login_attributes: UserAttributeMap | null;
  structured_attributes?: StructuredUserAttributes;
  user_group_memberships?: { id: number; is_group_manager: boolean }[];
  is_installer: boolean;
  has_invited_second_user: boolean;
  has_question_and_dashboard: boolean;
  slack_account_status?: "active" | "inactive" | null;
  can_write_any_collection: boolean;
  personal_collection_id: CollectionId | null;
  tenant_collection_id: CollectionId | null;
  sso_source:
    | "jwt"
    | "ldap"
    | "google"
    | "scim"
    | "saml"
    | "oidc"
    | "slack"
    | null;
  has_used_password?: boolean;
  custom_homepage: {
    dashboard_id: DashboardId;
  } | null;
  permissions?: UserPermissions;
}

export interface UserListResult {
  id: UserId;
  first_name: string | null;
  last_name: string | null;
  common_name: string;
  email: string;
  /**
   * `null` for API-key users (see `include-personal-collection-ids`
   * in `collections/models/collection.clj`).
   */
  personal_collection_id: CollectionId | null;
  structured_attributes?: StructuredUserAttributes;
}

export interface UserListMetadata {
  total: number;
}

// Used when hydrating `creator` property
export type UserInfo = Pick<
  BaseUser,
  | "id"
  | "common_name"
  | "first_name"
  | "last_name"
  | "email"
  | "date_joined"
  | "last_login"
  | "is_superuser"
  | "is_qbnewb"
  | "is_active"
>;

export type UserListQuery = {
  recipients?: boolean;
} & PaginationRequest;

export type UserLoginHistoryItem = {
  timestamp: string;
  device_description: string;
  ip_address: string;
  location: string;
  active: boolean;
  timezone: string | null;
};

export type UserLoginHistory = UserLoginHistoryItem[];

export type InviteTarget = {
  type: "dashboard" | "question";
  id: number;
  name: string;
};

export type CreateUserRequest = {
  email: string;
  first_name?: string;
  last_name?: string;
  user_group_memberships?: { id: number; is_group_manager: boolean }[];
  login_attributes?: UserAttributeMap;
  password?: string;
  source?: "setup" | "admin";
  invite_target?: InviteTarget;
};

export type UpdatePasswordRequest = {
  id: UserId;
  password: string;
  old_password?: string;
};

export type ForcePasswordResetRequest = (
  | { user_ids: UserId[]; all?: never }
  | { all: true; include_self?: boolean; user_ids?: never }
) & {
  send_email?: boolean;
};

export type ForcePasswordResetResponse = {
  users_reset: number;
  emails_queued: number;
};

export type ListUsersRequest = {
  status?: "deactivated" | "all";
  query?: string;
  group_id?: number;
  include_deactivated?: boolean;
  tenancy?: UserTenancy;
  tenant_id?: number;
} & PaginationRequest;

export type ListUsersResponse = {
  data: User[];
} & PaginationResponse;

export type UpdateUserRequest = {
  id: UserId;
  email?: string | null;
  first_name?: string | null;
  last_name?: string | null;
  locale?: string | null;
  is_group_manager?: boolean;
  is_superuser?: boolean;
  login_attributes?: UserAttributeMap | null;
  user_group_memberships?: { id: number; is_group_manager: boolean }[];
};

export type UserKeyValue =
  | { namespace: "test"; key: string; value: any }
  | { namespace: "indicator-menu"; key: string; value: string[] }
  | {
      namespace: "user_acknowledgement";
      key: string;
      value: boolean;
    }
  | {
      namespace: "last_download_format";
      key: string;
      value: {
        last_download_format: ExportFormat;
        last_table_download_format: TableExportFormat;
      };
    }
  | {
      namespace: "transforms";
      key: string;
      value: "tree" | "alphabetical" | "last-modified";
    }
  | {
      namespace: "data_studio";
      key: "isNavbarOpened" | "hasSeenGuide";
      value: boolean;
    }
  | {
      namespace: "monitor";
      key: "isNavbarOpened";
      value: boolean;
    }
  | {
      namespace: "embedding_hub";
      key: "isNavbarOpened";
      value: boolean;
    }
  | {
      namespace: "dependency_diagnostics";
      key: string;
      value: DependencyDiagnosticsUserParams;
    }
  | {
      namespace: "content_diagnostics";
      key: "stale";
      value: ContentDiagnosticsStaleUserParams;
    }
  | {
      namespace: "content_diagnostics";
      key: "slow";
      value: ContentDiagnosticsSlowUserParams;
    }
  | {
      namespace: "content_diagnostics";
      key: "duplicated";
      value: ContentDiagnosticsDuplicatedUserParams;
    }
  | {
      namespace: "content_diagnostics";
      key: "empty";
      value: ContentDiagnosticsImbalancedUserParams;
    }
  | {
      namespace: "content_diagnostics";
      key: "sparse";
      value: ContentDiagnosticsImbalancedUserParams;
    }
  | {
      namespace: "content_diagnostics";
      key: "crowded";
      value: ContentDiagnosticsImbalancedUserParams;
    }
  | {
      namespace: "schema_viewer";
      key: "last_database";
      value: {
        databaseId: DatabaseId;
        schema?: SchemaName;
      };
    }
  | {
      namespace: "schema_viewer";
      key: `${DatabaseId}__${SchemaName}`;
      value: {
        table_ids: TableId[];
      };
    };

export type UserKeyValueKey = Pick<UserKeyValue, "namespace" | "key">;

export type DeleteUserKeyValueRequest = UserKeyValueKey;

export type GetUserKeyValueRequest = UserKeyValueKey;

export type UpdateUserKeyValueRequest = UserKeyValue & {
  expires_at?: string;
};

export type UserTenancy = "internal" | "external" | "all";
