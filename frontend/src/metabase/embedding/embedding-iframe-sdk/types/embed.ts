import type { CollectionBrowserListColumns } from "embedding-sdk-bundle/components/public/CollectionBrowser";
import type {
  EntityTypeFilterKeys,
  MetabaseAuthMethod,
  MetabaseTheme,
  SqlParameterValues,
} from "embedding-sdk-bundle/types";
import type { ParameterChangePayload } from "embedding-sdk-bundle/types/dashboard";
import type {
  NavigatedEntityParameterChangePayload,
  NavigatedEntityParameters,
} from "embedding-sdk-bundle/types/navigation";
import type { SqlParameterChangePayload } from "embedding-sdk-bundle/types/question";
import type { MetabaseError } from "embedding-sdk-shared/errors";
import type { MetabaseErrorCode } from "embedding-sdk-shared/errors/error-code";
import type { ParameterValues } from "metabase/embedding-sdk/types/dashboard";
import type {
  MetabaseEmbeddingSessionToken,
  MetabaseFetchRequestTokenFn,
} from "metabase/embedding-sdk/types/refresh-token";
import type { StrictUnion } from "metabase/embedding-sdk/types/utils";
import type { EmbeddingEntityType } from "metabase/redux/store/embedding-data-picker";
import type { EmbeddedAnalyticsJsEventSchema } from "metabase-types/analytics/embedded-analytics-js";
import type { CollectionId } from "metabase-types/api";
import type { EntityToken } from "metabase-types/api/entity";

/** Events that the embed.js script listens for. */
export type SdkIframeEmbedTagMessage =
  | SdkIframeEmbedTagTransportMessage
  | SdkIframeEmbedComponentTagMessage;

export type SdkIframeEmbedTagTransportMessage =
  | SdkIframeEmbedTagIframeReadyMessage
  | SdkIframeEmbedTagRequestSessionTokenMessage
  | SdkIframeEmbedTagHandleLinkMessage
  | SdkIframeEmbedTagRequestGuestTokenRefreshMessage;

export type SdkIframeEmbedTagIframeReadyMessage = {
  type: "metabase.embed.iframeReady";
};
export type SdkIframeEmbedTagRequestSessionTokenMessage = {
  type: "metabase.embed.requestSessionToken";
};
export type SdkIframeEmbedTagHandleLinkMessage = {
  type: "metabase.embed.handleLink";
  data: { url: string; requestId: string };
};
export type SdkIframeEmbedTagRequestGuestTokenRefreshMessage = {
  type: "metabase.embed.requestGuestTokenRefresh";
  data: {
    expiredToken: string;
  };
};

export type SdkIframeEmbedMessage =
  | SdkIframeEmbedSetSettingsMessage
  | SdkIframeEmbedSubmitSessionTokenMessage
  | SdkIframeEmbedReportAuthenticationError
  | SdkIframeEmbedReportAnalytics
  | SdkIframeEmbedHandleLinkResponse
  | SdkIframeEmbedSubmitRefreshedGuestTokenMessage
  | SdkIframeEmbedNavigateToDataAppPathMessage;

export type SdkIframeEmbedSetSettingsMessage = {
  type: "metabase.embed.setSettings";
  data: SdkIframeEmbedSettings;
};
export type SdkIframeEmbedSubmitSessionTokenMessage = {
  type: "metabase.embed.submitSessionToken";
  data: {
    /**
     * Use "provider-managed" when the host owns the session,
     * so the iframe does not save it to SAML token storage.
     **/
    authMethod: MetabaseAuthMethod | "provider-managed";
    sessionToken: MetabaseEmbeddingSessionToken;
  };
};
export type SdkIframeEmbedReportAuthenticationError = {
  type: "metabase.embed.reportAuthenticationError";
  data: {
    error: MetabaseError<MetabaseErrorCode, unknown>;
  };
};
export type SdkIframeEmbedReportAnalytics = {
  type: "metabase.embed.reportAnalytics";
  data: {
    usageAnalytics: EmbeddedAnalyticsJsEventSchema;
    embedHostUrl: string;
  };
};
export type SdkIframeEmbedHandleLinkResponse = {
  type: "metabase.embed.handleLinkResponse";
  data: { requestId: string; handled: boolean };
};
export type SdkIframeEmbedSubmitRefreshedGuestTokenMessage = {
  type: "metabase.embed.submitRefreshedGuestToken";
  data: {
    guestToken: string;
  };
};
export type SdkIframeEmbedNavigateToDataAppPathMessage = {
  type: "metabase.embed.navigateToDataAppPath";
  data: {
    path: string;

    /**
     * A number that goes up with each request. The React SDK `DataApp` sets it. `embed.js` does not.
     * The iframe sends it back in every later `dataAppPathChange`, so the host can tell which reports came before this request.
     */
    navigationId?: number;
  };
};

export type SdkIframeEmbedComponentTagMessage =
  | {
      type: "metabase.embed.parametersChange";
      data: ParameterChangePayload;
    }
  | {
      type: "metabase.embed.sqlParametersChange";
      data: SqlParameterChangePayload;
    }
  | {
      type: "metabase.embed.navigatedEntityParametersChange";
      data: NavigatedEntityParameterChangePayload;
    }
  | SdkIframeEmbedTagDataAppPathChangeMessage;

/**
 * Sent when the user moves to another page in a data app, so the host can show that page in its `path`.
 * The iframe does not send it for navigation the host requested.
 *
 * @example
 * { type: "metabase.embed.dataAppPathChange", data: { path: "boba-hq/orders?status=open", navigationId: 3 } }
 */
type SdkIframeEmbedTagDataAppPathChangeMessage = {
  type: "metabase.embed.dataAppPathChange";
  data: {
    path: string;

    /**
     * The ID of the last `navigateToDataAppPath` request the iframe handled. It is absent until the iframe handles one.
     * A host request and a user click can cross in flight. If the ID is not the ID of the host's latest request,
     * the host drops the report, because the iframe has not yet handled that request and is about to leave this page.
     */
    navigationId?: number;
  };
};

// --- Embed Option Interfaces ---

export type DashboardEmbedOptions = StrictUnion<
  { dashboardId: number | string | null } | { token: EntityToken }
> & {
  componentName: "metabase-dashboard";

  drills?: boolean;
  autoRefreshInterval?: number;
  withTitle?: boolean;
  withDownloads?: boolean;
  withSubscriptions?: boolean;

  // parameters
  initialParameters?: ParameterValues;
  parameters?: ParameterValues;
  hiddenParameters?: string[];
  enableEntityNavigation?: boolean;
  navigatedEntityParameters?: NavigatedEntityParameters;

  customContext?: string | Record<string, unknown>;

  // incompatible options
  template?: never;
  questionId?: never;
};

export type QuestionEmbedOptions = StrictUnion<
  { questionId: number | string | null } | { token: EntityToken }
> & {
  componentName: "metabase-question";

  drills?: boolean;
  withTitle?: boolean;
  withDownloads?: boolean;
  withAlerts?: boolean;
  targetCollection?: CollectionId;
  entityTypes?: EntityTypeFilterKeys[];
  isSaveEnabled?: boolean;
  isTitleEditable?: boolean;

  // parameters
  initialSqlParameters?: SqlParameterValues;
  sqlParameters?: SqlParameterValues;
  hiddenParameters?: string[];

  customContext?: string | Record<string, unknown>;

  // incompatible options
  template?: never;
  dashboardId?: never;
};

// The embed setup wizard extends the runtime options with locked parameters;
// the runtime accepts the key, so the types live here with the options they
// extend.
export type SdkIframeDashboardEmbedSettings = DashboardEmbedOptions & {
  lockedParameters?: string[];
};

export type SdkIframeQuestionEmbedSettings = QuestionEmbedOptions & {
  lockedParameters?: string[];
};

export interface ExplorationEmbedOptions {
  componentName: "metabase-question";
  template: "exploration";

  isSaveEnabled?: boolean;
  targetCollection?: CollectionId;
  entityTypes?: EntityTypeFilterKeys[];

  // incompatible options
  dashboardId?: never;
  questionId?: never;
  token?: never;
}

export interface BrowserEmbedOptions {
  componentName: "metabase-browser";

  /** Which collection to start from? */
  initialCollection: CollectionId | "all";

  /** Whether the content manager is in read-only mode. Defaults to true. */
  readOnly?: boolean;

  /** Which columns to show on the collection browser */
  collectionVisibleColumns?: CollectionBrowserListColumns[];

  /** How many items to show per page in the collection browser */
  collectionPageSize?: number;

  /** Which entities to show on the collection browser */
  collectionEntityTypes?: CollectionBrowserEntityTypes[];

  /** Whether to show questions that belong to a dashboard in the collection browser. Defaults to false. */
  collectionShowDashboardQuestions?: boolean;

  /** Which entities to show on the question's data picker */
  dataPickerEntityTypes?: EmbeddingEntityType[];

  /** Whether to show the "New question" button. Defaults to true. */
  withNewQuestion?: boolean;

  /** Whether to show the "New dashboard" button. Defaults to true. Only applies when readOnly is false. */
  withNewDashboard?: boolean;

  /** Whether to enable internal entity navigation (links to dashboards/questions). Defaults to false. */
  enableEntityNavigation?: boolean;

  /** Whether question titles can be edited. Defaults to true. Only applies when readOnly is false. */
  isQuestionTitleEditable?: boolean;

  template?: never;
  questionId?: never;
  dashboardId?: never;
  token?: never;
}

export interface MetabotEmbedOptions {
  componentName: "metabase-metabot";

  /** Layout mode for the metabot interface */
  layout?: "auto" | "sidebar" | "stacked";

  /**
   * The collection to save a question to
   */
  targetCollection?: CollectionId;

  /**
   * Whether the save button is enabled
   */
  isSaveEnabled?: boolean;

  // incompatible options
  template?: never;
  questionId?: never;
  dashboardId?: never;
  token?: never;
}

export interface DataAppEmbedOptions {
  componentName: "metabase-data-app";
  path: string;

  theme?: never;
  template?: never;
  questionId?: never;
  dashboardId?: never;
  token?: never;
}

type CollectionBrowserEntityTypes =
  | "collection"
  | "dashboard"
  | "question"
  | "model";

export type SdkIframeEmbedBaseSettings = {
  isGuest?: boolean;
  apiKey?: string;
  instanceUrl: string;
  theme?: MetabaseTheme;
  locale?: string;
  preferredAuthMethod?: MetabaseAuthMethod;
  jwtProviderUri?: string;
  fetchRequestToken?: MetabaseFetchRequestTokenFn;

  /** Whether we should use the existing user session (i.e. admin user's cookie) */
  useExistingUserSession?: boolean;

  /**
   * URL endpoint for fetching and refreshing guest embed JWT tokens (iframe only, not applicable for SDK's guest mode).
   * Supports both token refresh on expiry and initial token fetch when no static token is provided.
   * In both cases, this works with guest embed components (metabase-dashboard and metabase-question).
   * The endpoint should return { jwt: string } with the new token.
   */
  guestEmbedProviderUri?: string;

  // Whether the embed is running on localhost. Cannot be set by the user.
  _isLocalhost?: boolean;

  // Full URL of the host page embedding Metabase. Cannot be set by the user.
  _embedReferrer?: string;

  pluginsConfig?: {
    // Callback to handle link clicks. Return { handled: true } to prevent default navigation.
    handleLink?: (url: string) => { handled: boolean };
  };

  // Type inlined (not CustomVizDisplayType) so hovering the public setting shows the format.
  /**
   * Opt-in support for EE custom visualization plugins inside the embed.
   *
   * Pass an allowlist of `custom:`-prefixed plugin identifiers (manifest
   * `name`), e.g. `["custom:Thumbs", "custom:Calendar"]`. Only
   * listed plugins are loaded. Omit or pass `[]` to disable.
   *
   * Ignored in guest embeds: custom visualizations need an authenticated
   * user.
   */
  allowedCustomVisualizations?: `custom:${string}`[];
};

export type SdkIframeEmbedAuthTypeSettings = {
  isSso: boolean;
  isGuest: boolean;
};

export type SdkIframeEmbedTemplateSettings =
  | DashboardEmbedOptions
  | QuestionEmbedOptions
  | ExplorationEmbedOptions
  | BrowserEmbedOptions
  | MetabotEmbedOptions
  | DataAppEmbedOptions;

/** Settings used by the sdk embed route */
export type SdkIframeEmbedSettings = Omit<
  SdkIframeEmbedBaseSettings,
  "fetchRequestToken"
> &
  SdkIframeEmbedTemplateSettings;

export type SdkIframeEmbedElementSettings = SdkIframeEmbedBaseSettings &
  (
    | DashboardEmbedOptions
    | QuestionEmbedOptions
    | (Omit<ExplorationEmbedOptions, "questionId"> & {
        questionId: "new" | "new-native";
      })
    | BrowserEmbedOptions
    | MetabotEmbedOptions
    | DataAppEmbedOptions
  );

export type SdkIframeEmbedEvent = { type: "ready" };

export type SdkIframeEmbedEventHandler = () => void;

/** Keys that can be used to update the embed settings */
export type SdkIframeEmbedSettingKey =
  | keyof SdkIframeEmbedBaseSettings
  | keyof SdkIframeDashboardEmbedSettings
  | keyof SdkIframeQuestionEmbedSettings
  | keyof ExplorationEmbedOptions
  | keyof BrowserEmbedOptions
  | keyof MetabotEmbedOptions
  | keyof DataAppEmbedOptions;
