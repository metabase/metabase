import type { BaseEntityId } from "./entity-id";

export type DataAppId = number;

/**
 * A data app: its manifest fields, plus a bundle cached in the app DB and
 * served at `/apps/:slug`.
 */
export interface DataApp {
  id: DataAppId;
  /** Stable identifier shared by the app's copies across instances. */
  entity_id: string;
  /** The app's slug. */
  slug: string;
  name: string;
  /** Optional one-line summary of what the app does. */
  description: string | null;
  /** Data app contract version the app was built for; 1 when the manifest declares none. */
  version: number;
  /**
   * Whether `version` is older than the one this Metabase serves. Admin-only:
   * regular users never receive an outdated app.
   */
  outdated: boolean;
  /** Path to the built bundle, relative to the app's directory. */
  bundle_path: string;
  /** Admin toggle. When false the app is not served. */
  enabled: boolean;
  /** The collection that contains this app's saved questions and models. */
  resource_collection_id: number;
  /**
   * External origins the app's sandboxed bundle may `fetch`/XHR. Empty means
   * none (Metabase data still flows through the SDK). Each entry is an origin,
   * optionally with a `*.` wildcard.
   */
  allowed_hosts: string[];
  /**
   * Entity ids of the HTTP actions the app may call, including ids that name no live action. Only superusers receive
   * it.
   */
  allowed_actions: BaseEntityId[];
  /**
   * The entity ids in `allowed_actions` that name no live HTTP action. The app doesn't open while there are any. Only
   * superusers receive it.
   */
  missing_actions?: BaseEntityId[];
  /** SHA-256 of the cached bundle; `null` while the app has none. */
  bundle_hash: string | null;
  created_at: string;
  updated_at: string;
}

/**
 * Status of the connected repository as it relates to data apps. The connection
 * itself (URL / branch / token) is configured on the remote-sync settings page.
 */
export interface DataAppRepoStatus {
  /** Whether a repository is connected via remote-sync. */
  configured: boolean;
  /** The connected repository URL, or `null` when none is connected. */
  url: string | null;
}

export interface SetDataAppEnabledRequest {
  slug: string;
  enabled: boolean;
}

export interface SetDataAppAllowedActionsRequest {
  slug: string;
  entity_ids: BaseEntityId[];
}

export interface DataAppGroup {
  id: number;
  name: string;
  member_count: number;
  is_tenant_group: boolean;
}

export interface AddDataAppGroupsRequest {
  slug: string;
  group_ids: number[];
}

export interface RemoveDataAppGroupRequest {
  slug: string;
  group_id: number;
}

export interface DataAppMissingTable {
  id: number;
  name: string;
  schema: string | null;
  database_id: number;
  database_name: string;
}

export interface DataAppGroupPermissionWarning {
  group_id: number;
  missing_tables: DataAppMissingTable[];
}
