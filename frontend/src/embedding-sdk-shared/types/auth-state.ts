import type { SdkInitMarks } from "embedding-sdk-shared/lib/with-sdk-timing-marks";
import type { MetabaseEmbeddingSessionToken } from "metabase/embedding-sdk/types/refresh-token";
import type { EnterpriseSettings, User } from "metabase-types/api";

export const SDK_AUTH_STATE_KEY = "METABASE_EMBEDDING_SDK_AUTH_STATE";

/**
 * Status of the SDK authentication process.
 *
 * - "idle": No auth started
 * - "in-progress": Package is performing auth right now
 * - "completed": Package finished auth successfully, data is cached
 * - "error": Package auth failed, bundle should retry
 * - "skipped": Package explicitly skipped auth (useLegacyMonolithicBundle or non-JWT auth)
 */
export type SdkAuthStatus =
  | "idle"
  | "in-progress"
  | "completed"
  | "error"
  | "skipped";

/**
 * State of the SDK authentication shared between package and bundle via window.
 *
 * This allows the package to start auth while the bundle downloads,
 * and the bundle to use the pre-fetched auth data instead of re-fetching.
 */
export interface SdkAuthState {
  status: SdkAuthStatus;
  session?: MetabaseEmbeddingSessionToken;
  user?: User;
  siteSettings?: EnterpriseSettings;
  error?: Error;
  /** `performance.now()` when the bootstrap started auth. */
  startedAtMs?: number;
  /** `performance.now()` when the bootstrap had the user and settings. */
  completedAtMs?: number;
  /** `performance.now()` at the start and end of each auth request the bootstrap made. */
  initMarks?: SdkInitMarks;
  /** The bootstrap skipped the SSO discovery request because `jwtProviderUri` was passed. */
  isJwtProviderUriPassed?: boolean;
}
