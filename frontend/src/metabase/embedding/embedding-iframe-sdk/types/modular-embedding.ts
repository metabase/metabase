/**
 * Types for modular embedding web-components.
 *
 * This is the source of truth for all attributes accepted by modular embedding components.
 *
 * @module
 */

/**
 * Attributes for the `<metabase-dashboard>` web component.
 *
 * Embeds a Metabase dashboard. Provide either `dashboard-id` (for SSO embeds)
 * or `token` (for guest embeds), plus optional display configuration.
 */
export interface MetabaseDashboardAttributes {
  /**
   * The ID of the dashboard to embed. Can be a regular ID or an
   * [entity ID](https://www.metabase.com/docs/latest/installation-and-operation/serialization#entity-ids-work-with-embedding).
   * Only for SSO embeds — guest embeds set the ID with `token`.
   */
  "dashboard-id": number | string;

  /**
   * The token for guest embeds. Set automatically by the guest embed flow.
   *
   * @remarks Guest embed
   */
  token?: string;

  /**
   * Whether to show the dashboard title in the embed.
   *
   * @defaultValue true
   * @remarks Guest embed
   */
  "with-title"?: boolean;

  /**
   * Whether to show the button to download the dashboard as PDF and download question results.
   *
   * @defaultValue `true` on OSS/Starter, `false` on Pro/Enterprise
   * @remarks Guest embed
   */
  "with-downloads"?: boolean;

  /**
   * Whether to enable drill-through on the dashboard.
   *
   * @defaultValue true
   * @remarks Pro/Enterprise
   */
  drills?: boolean;

  /**
   * Auto-refresh interval in seconds. For example, `60` refreshes the
   * dashboard every 60 seconds.
   *
   * @remarks Pro/Enterprise, Guest embed
   */
  "auto-refresh-interval"?: number;

  /**
   * Whether to let people set up
   * [dashboard subscriptions](https://www.metabase.com/docs/latest/dashboards/subscriptions).
   * Subscriptions sent from embedded dashboards exclude links to Metabase items.
   *
   * @remarks Pro/Enterprise
   */
  "with-subscriptions"?: boolean;

  /**
   * Default values for dashboard filters, e.g. `{ 'productId': '42' }`.
   *
   * @remarks Pro/Enterprise, Guest embed
   */
  "initial-parameters"?: object;

  /**
   * Controlled dashboard filters values, e.g. `{ 'productId': '42' }`.
   * Setting this attribute supersedes `initial-parameters` as the seed
   * and stays in sync with subsequent mutations. Pair with the
   * `parameters-change` DOM event to track edits.
   *
   * @remarks Pro/Enterprise, Guest embed
   */
  parameters?: object;

  /**
   * List of filter names to hide from the dashboard, e.g. `['productId']`.
   *
   * @remarks Pro/Enterprise
   */
  "hidden-parameters"?: string[];

  /**
   * Whether to enable internal entity navigation (links to dashboards/questions).
   * Requires `drills` to be `true`
   *
   * @defaultValue false
   * @remarks Pro/Enterprise
   */
  "enable-entity-navigation"?: boolean;

  /**
   * Filter values for dashboards and SQL questions the user reaches through
   * entity navigation. Needs `enable-entity-navigation`. Keyed by the `navigationId` that the
   * `navigated-entity-parameters-change` DOM event reports, e.g.
   * `{ '<navigationId>': { 'productId': '42' } }`.
   * Each navigation gets a new `navigationId`, going back keeps it.
   * Each entry works like `parameters` and replaces the values of that visit:
   * keys you omit use their default, `null` clears a value. To keep the values
   * the click set, start from the event's `clickParameters`. A visit
   * without an entry keeps the click-behavior values and is not controlled.
   *
   * @remarks Pro/Enterprise
   */
  "navigated-entity-parameters"?: object;

  /**
   * Optional custom context string passed through to the guest token endpoint.
   *
   * @remarks Guest embed
   */
  "custom-context"?: string;
}

/**
 * Attributes for the `<metabase-question>` web component.
 *
 * Embeds a Metabase question (chart). Provide either `question-id` (for SSO embeds)
 * or `token` (for guest embeds), plus optional display configuration.
 * Use `question-id="new"` to embed the query builder exploration interface.
 * Use `question-id="new-native"` to embed the SQL editor interface.
 */
export interface MetabaseQuestionAttributes {
  /**
   * The ID of the question to embed. Can be a regular ID or an
   * [entity ID](https://www.metabase.com/docs/latest/installation-and-operation/serialization#entity-ids-work-with-embedding).
   * Use `"new"` to embed the query builder, or `"new-native"` to embed the SQL editor.
   * Only for SSO embeds — guest embeds use `token`.
   */
  "question-id": number | string;

  /**
   * The token for guest embeds. Set automatically by the guest embed flow.
   *
   * @remarks Guest embed
   */
  token?: string;

  /**
   * Whether to show the question title in the embed.
   *
   * @defaultValue true
   * @remarks Guest embed
   */
  "with-title"?: boolean;

  /**
   * Whether to show download buttons for question results.
   *
   * @defaultValue `true` on OSS/Starter, `false` on Pro/Enterprise
   * @remarks Guest embed
   */
  "with-downloads"?: boolean;

  /**
   * Whether to show the alerts button.
   *
   * @defaultValue false
   * @remarks Pro/Enterprise
   */
  "with-alerts"?: boolean;

  /**
   * Whether to enable drill-through on the question.
   *
   * @defaultValue true
   * @remarks Pro/Enterprise
   */
  drills?: boolean;

  /**
   * Default values for SQL parameters, only applicable to native SQL questions,
   * e.g. `{ "productId": "42" }`.
   *
   * @remarks Pro/Enterprise, Guest embed
   */
  "initial-sql-parameters"?: object;

  /**
   * Controlled SQL parameter values, e.g. `{ "productId": "42" }`. Setting
   * this attribute supersedes `initial-sql-parameters` as the seed and
   * stays in sync with subsequent mutations. Pair with the
   * `sql-parameters-change` DOM event to track edits.
   *
   * @remarks Pro/Enterprise, Guest embed
   */
  "sql-parameters"?: object;

  /**
   * List of parameter names to hide from the question.
   *
   * @remarks Pro/Enterprise
   */
  "hidden-parameters"?: string[];

  /**
   * Whether the save button is enabled.
   *
   * @defaultValue false
   * @remarks Pro/Enterprise
   */
  "is-save-enabled"?: boolean;

  /**
   * Whether the title can be edited. Requires `is-save-enabled`.
   *
   * @defaultValue true
   */
  "is-title-editable"?: boolean;

  /**
   * The collection to save a question to. Values: regular ID, entity ID,
   * `"personal"`, `"root"`.
   *
   * @remarks Pro/Enterprise
   */
  "target-collection"?: number | string;

  /**
   * Which entity types to show in the question's data picker,
   * e.g. `["model", "table"]`.
   *
   * @remarks Pro/Enterprise, Guest embed
   */
  "entity-types"?: ("model" | "table" | "metric" | "semantic-layer")[];

  /**
   * Optional custom context string passed through to the guest token endpoint.
   *
   * @remarks Guest embed
   */
  "custom-context"?: string;
}

/**
 * Attributes for the `<metabase-browser>` web component.
 *
 * Embeds a collection browser so people can navigate collections and open
 * dashboards or questions. Only available for authenticated (SSO) modular embeds.
 *
 * @remarks Pro/Enterprise
 */
export interface MetabaseBrowserAttributes {
  /**
   * Which collection to start from. Values: regular ID, entity ID, `"root"` for
   * the top-level "Our Analytics" collection, `"personal"` for the viewer's
   * personal collection, `"tenant"` for the viewer's tenant collection, or
   * `"all"` to show everything the viewer can access: their personal collection
   * plus the shared collections. People who aren't tenant members get an error
   * for `"tenant"`.
   */
  "initial-collection": number | string;

  /**
   * Whether the content manager is in read-only mode. When `true`, people can
   * interact with items (filter, summarize, drill-through) but can't save.
   * When `false`, they can create and edit items.
   *
   * @defaultValue true
   */
  "read-only"?: boolean;

  /**
   * An array of columns to show in the collection browser:
   * `type`, `name`, `description`, `lastEditedBy`, `lastEditedAt`, `archive`.
   */
  "collection-visible-columns"?: (
    | "type"
    | "name"
    | "description"
    | "lastEditedBy"
    | "lastEditedAt"
    | "archive"
  )[];

  /**
   * How many items to show per page in the collection browser.
   */
  "collection-page-size"?: number;

  /**
   * An array of entity types to show in the collection browser:
   * `collection`, `dashboard`, `question`, `model`.
   */
  "collection-entity-types"?: (
    | "collection"
    | "dashboard"
    | "question"
    | "model"
  )[];

  /**
   * An array of entity types to show in the question's data picker:
   * `model`, `table`, `metric`, `semantic-layer`.
   */
  "data-picker-entity-types"?: (
    | "model"
    | "table"
    | "metric"
    | "semantic-layer"
  )[];

  /**
   * Whether to show the "New question" button.
   *
   * @defaultValue true
   */
  "with-new-question"?: boolean;

  /**
   * Whether to show the "New dashboard" button.
   * Only applies when `read-only` is `false`.
   *
   * @defaultValue true
   */
  "with-new-dashboard"?: boolean;

  /**
   * Whether to enable internal entity navigation (links to dashboards/questions).
   *
   * @defaultValue false
   */
  "enable-entity-navigation"?: boolean;

  /**
   * Whether question titles can be edited. Needs
   * `read-only="false"`.
   *
   * @defaultValue true
   */
  "is-question-title-editable"?: boolean;
}

/**
 * Attributes for the `<metabase-metabot>` web component.
 *
 * Embeds the AI chat interface. Only available for authenticated (SSO) modular embeds.
 *
 * @remarks Pro/Enterprise
 */
export interface MetabaseMetabotAttributes {
  /**
   * How should the browser position the visualization with respect to the chat
   * interface. `auto` uses `stacked` on mobile and `sidebar` on larger screens.
   *
   * @defaultValue "auto"
   */
  layout?: "auto" | "sidebar" | "stacked";

  /**
   * Whether the save button is enabled.
   *
   * @defaultValue false
   */
  "is-save-enabled"?: boolean;

  /**
   * The collection to save a question to.
   */
  "target-collection"?: number | string;
}

/**
 * Attributes for the `<metabase-data-app>` web component.
 *
 * Embeds a Metabase data app. Only available for authenticated (SSO) modular embeds.
 *
 * @remarks Pro/Enterprise
 **/
export interface MetabaseDataAppAttributes {
  /**
   * App slug, optionally followed by routes and query parameters.
   *
   * For example, `my-app` or `my-app/orders/details?tab=summary`.
   **/
  path: string;
}

/**
 * Settings for `defineMetabaseConfig()`.
 *
 * Page-level configuration shared by every web component on the page.
 */
export interface MetabaseConfig {
  /**
   * The URL of your Metabase, like `https://youlooknicetoday.metabaseapp.com`.
   */
  instanceUrl: string;

  /**
   * Whether the components authenticate as guest embeds, with a signed JWT
   * instead of a Metabase session. See
   * [Configure a guest embed](https://www.metabase.com/docs/latest/embedding/config#configure-a-guest-embed).
   *
   * @defaultValue false
   */
  isGuest?: boolean;

  /**
   * Guest embeds only. Your app's endpoint that signs guest tokens. The embed
   * calls this endpoint for a token on load, and again when the current token
   * expires. The endpoint should return `{ jwt: string }`. See
   * [Configure a guest embed](https://www.metabase.com/docs/latest/embedding/config#configure-a-guest-embed).
   */
  guestEmbedProviderUri?: string;

  /**
   * The display language for every embed, as an ISO language code like `en`
   * or `de`. Defaults to your Metabase instance's locale. See
   * [Set the language](https://www.metabase.com/docs/latest/embedding/config#set-the-language).
   */
  locale?: string;

  /**
   * Colors, fonts, and per-component appearance overrides. See
   * [Appearance](https://www.metabase.com/docs/latest/embedding/appearance).
   */
  theme?: object;

  /**
   * Plugins that customize component behavior. Web components support
   * `handleLink`, for customizing what happens when people click a link.
   * See [Web component plugins](https://www.metabase.com/docs/latest/embedding/config#web-component-plugins).
   */
  pluginsConfig?: {
    /**
     * Called when people click a link in an embed. Return `{ handled: true }`
     * to handle the link yourself, or `{ handled: false }` to open the link
     * in a new tab.
     */
    handleLink?: (url: string) => { handled: boolean };
  };

  /**
   * The custom visualizations that components on the page can load, each
   * prefixed with `custom:`, like `["custom:Calendar Heatmap"]`. Not available
   * in guest embeds. See
   * [Custom visualizations in embeds](https://www.metabase.com/docs/latest/embedding/custom-visualizations).
   */
  allowedCustomVisualizations?: `custom:${string}`[];

  /**
   * SSO embeds only. Which SSO method to use. If you've set up both SAML and
   * JWT, embeds default to SAML. See
   * [Authentication](https://www.metabase.com/docs/latest/embedding/authentication#if-both-saml-and-jwt-are-enabled-modular-embedding-will-default-to-saml).
   */
  preferredAuthMethod?: "jwt" | "saml";

  /**
   * SSO embeds with JWT only. The URL of your JWT provider. When set, embeds
   * use JWT and skip the request that discovers the SSO method.
   */
  jwtProviderUri?: string;

  /**
   * SSO embeds with JWT only. A function that fetches the JWT for embeds. See
   * [Customizing JWT authentication](https://www.metabase.com/docs/latest/embedding/authentication#customizing-jwt-authentication).
   */
  fetchRequestToken?: () => Promise<{ jwt: string }>;

  /**
   * Development only. Whether to render embeds with your own Metabase
   * session. Only supported in Google Chrome. See
   * [Preview embeds during development](https://www.metabase.com/docs/latest/embedding/config#preview-embeds-during-development).
   *
   * @defaultValue false
   */
  useExistingUserSession?: boolean;

  /**
   * Development only. An API key from your Metabase, which embeds use to
   * render on localhost. See
   * [Preview embeds during development](https://www.metabase.com/docs/latest/embedding/config#preview-embeds-during-development).
   */
  apiKey?: string;
}

/**
 * Used to enforce types in frontend/src/metabase/embedding/embedding-iframe-sdk/embed.ts
 *
 * @internal
 */
export interface ComponentToAttributes {
  "metabase-question": MetabaseQuestionAttributes;
  "metabase-dashboard": MetabaseDashboardAttributes;
  "metabase-browser": MetabaseBrowserAttributes;
  "metabase-metabot": MetabaseMetabotAttributes;
  "metabase-data-app": MetabaseDataAppAttributes;
}
