import {
  type OnBeforeRequestHandlerConfig,
  PLUGIN_API,
  type RequestMethod,
} from "metabase/api/client";
import { PLUGIN_CONTENT_TRANSLATION } from "metabase/content-translation/plugins";
import { isEmbedPreview } from "metabase/embedding/config";
import { sessionPropertiesPath } from "metabase/settings";

type EmbedType = "guest" | "static" | "public";

const getBaseUrlByEmbedType = (embedType: EmbedType): string =>
  ({
    guest: "/api/embed",
    static: "/api/embed",
    public: "/api/public",
  })[embedType];

export const GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATH =
  "/api/ee/custom-viz-plugin/guest";

const EMBED_PREVIEW_API_BASE = "/api/preview_embed";

const getIgnoreOverridePatterns = () => [
  sessionPropertiesPath,
  PLUGIN_CONTENT_TRANSLATION.getDictionaryBasePath,
  // `/api/frontend-errors` only exists at the canonical path (see
  // metabase.frontend-errors.api) — rewriting it would 404.
  "/api/frontend-errors",
  // authorized by the token in its path, with no `/api/embed` twin
  GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATH,
  // the backend returns the bundle urls of a preview with this base
  EMBED_PREVIEW_API_BASE,
];

/**
 * URL patterns used for matching and transforming API requests in Guest Embed mode.
 * These patterns are needed only for endpoints that have different parameter names/path/structure for `/embed`
 */
const URL_PATTERNS = {
  CARD_QUERY: `/api/card/:cardId/query`,
  CARD_PIVOT_QUERY: `/api/card/pivot/:cardId/query`,
  CARD_PARAMETER_VALUES: `/api/card/:cardId/params/:paramId/values`,
  CARD_PARAMETER_SEARCH: `/api/card/:cardId/params/:paramId/search/:query`,
  CARD_PARAMETER_REMAPPING: `/api/card/:cardId/params/:paramId/remapping`,
  DASHBOARD_PARAMETER_VALUES: `/api/dashboard/:dashId/params/:paramId/values`,
  DASHBOARD_PARAMETER_SEARCH: `/api/dashboard/:dashId/params/:paramId/search/:query`,
  DASHBOARD_PARAMETER_REMAPPING: `/api/dashboard/:dashId/params/:paramId/remapping`,
} as const;

/**
 * Mapping of API endpoints to their Guest Embed equivalents.
 * Each transformation specifies the embed URL and HTTP method to use.
 */
const EMBED_URL_TRANSFORMATIONS: Record<
  string,
  (data: { embedType: EmbedType }) => {
    url: string;
    method: RequestMethod;
  }
> = {
  [URL_PATTERNS.CARD_QUERY]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/card/:token/query`,
    method: "GET",
  }),
  [URL_PATTERNS.CARD_PIVOT_QUERY]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/pivot/card/:token/query`,
    method: "GET",
  }),
  [URL_PATTERNS.CARD_PARAMETER_VALUES]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/card/:entityIdentifier/params/:paramId/values`,
    method: "GET",
  }),
  [URL_PATTERNS.CARD_PARAMETER_SEARCH]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/card/:entityIdentifier/params/:paramId/search/:query`,
    method: "GET",
  }),
  [URL_PATTERNS.CARD_PARAMETER_REMAPPING]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/card/:entityIdentifier/params/:paramId/remapping`,
    method: "GET",
  }),
  [URL_PATTERNS.DASHBOARD_PARAMETER_VALUES]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/dashboard/:entityIdentifier/params/:paramId/values`,
    method: "GET",
  }),
  [URL_PATTERNS.DASHBOARD_PARAMETER_SEARCH]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/dashboard/:entityIdentifier/params/:paramId/search/:query`,
    method: "GET",
  }),
  [URL_PATTERNS.DASHBOARD_PARAMETER_REMAPPING]: ({ embedType }) => ({
    url: `${getBaseUrlByEmbedType(embedType)}/dashboard/:entityIdentifier/params/:paramId/remapping`,
    method: "GET",
  }),
} as const;

type RequestData = {
  method: RequestMethod;
  url: string;
  headers?: Record<string, string>;
};

/**
 * Converts a URL pattern with parameters (e.g., "/api/card/:id/query")
 * into a regular expression that can match actual URLs.
 *
 * @example
 * matchUrlPattern("/api/card/:id/query", "/api/card/123/query") // returns true
 * matchUrlPattern("/api/card/:id/query", "/api/card/123/edit") // returns false
 */
export function matchUrlPattern(pattern: string, url: string): boolean {
  const regexString = pattern
    .replace(/[-\/\\^$*+?.()|[\]{}]/g, "\\$&")
    .replace(/:([a-zA-Z0-9_]+)/g, "([^/]+)");

  const regex = new RegExp(`^${regexString}$`);

  return regex.test(url);
}

/**
 * Finds the URL pattern that matches the given URL.
 */
function findMatchingPattern(url: string): string | null {
  for (const pattern of Object.values(URL_PATTERNS)) {
    if (matchUrlPattern(pattern, url)) {
      return pattern;
    }
  }
  return null;
}

/**
 * Determines the appropriate request transformation for a given URL.
 * Returns null if no transformation is needed.
 */
function getRequestTransformation({
  method,
  embedType,
  url,
  headers,
}: RequestData & { embedType: EmbedType }): RequestData | null {
  const matchedPattern = findMatchingPattern(url);

  if (
    getIgnoreOverridePatterns().some(
      (endpoint) => endpoint && url.includes(endpoint),
    )
  ) {
    return null;
  }

  // No transformation needed if pattern doesn't match
  if (!matchedPattern) {
    return { method, url, headers };
  }

  // Apply the transformation for this pattern
  const transformation = EMBED_URL_TRANSFORMATIONS[matchedPattern]({
    embedType,
  });
  if (!transformation) {
    return { method, url, headers };
  }

  return {
    ...transformation,
    headers,
  };
}

/**
 * Replaces the standard API base path with the embed API base path.
 */
function replaceWithEmbedBase({
  embedType,
  url,
}: {
  embedType: EmbedType;
  url: string;
}): string {
  const baseUrl = getBaseUrlByEmbedType(embedType);

  if (url.includes("/api") && !url.includes(baseUrl)) {
    return url.replace("/api", baseUrl);
  }

  return url;
}

export const overrideRequests = async ({
  embedType,
  method,
  url,
  headers,
  data,
}: OnBeforeRequestHandlerConfig & {
  embedType: EmbedType;
}) => {
  const transformation = getRequestTransformation({
    method,
    embedType,
    url,
    headers,
  });

  if (!transformation) {
    return { method, url, headers, data };
  }

  // The matched embed endpoints address the entity by token/uuid
  // (`:entityIdentifier`), never the real numeric id. Drop the id keys so they
  // don't trail along as `?cardId=`/`?dashId=` querystring params now that the
  // url has no `:cardId`/`:dashId` tag to consume them. The pipeline's merge
  // can't delete keys, so mutate the bag in place — the client defensively
  // copies it for exactly this.
  if (findMatchingPattern(url)) {
    delete data.cardId;
    delete data.dashId;
  }

  return {
    method: transformation.method,
    url: replaceWithEmbedBase({ embedType, url: transformation.url }),
    headers: transformation.headers ?? {},
    data,
  };
};

const EMBED_API_BASE_PATTERN = /^\/api\/embed(?=\/|$)/;
const GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATTERN = new RegExp(
  `^${GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATH}(?=/|$)`,
);

/**
 * In an embed preview (Metabase iframed in itself) the embed endpoints live
 * under `/api/preview_embed` instead of `/api/embed`, and so do the custom
 * visualization endpoints of guest embeds. Rewriting the base here lets call
 * sites hardcode the guest paths and stay preview-agnostic. The patterns are
 * anchored at the start so only the base path is replaced.
 */
export const rewriteEmbedPreviewUrl = async ({
  url,
}: OnBeforeRequestHandlerConfig) => {
  if (!isEmbedPreview()) {
    return;
  }
  if (EMBED_API_BASE_PATTERN.test(url)) {
    return { url: url.replace(EMBED_API_BASE_PATTERN, EMBED_PREVIEW_API_BASE) };
  }
  if (GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATTERN.test(url)) {
    return {
      url: url.replace(
        GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATTERN,
        `${EMBED_PREVIEW_API_BASE}/custom-viz-plugin`,
      ),
    };
  }
};

/**
 * Installs the embed-preview rewrite into its plugin slot. It runs after the
 * embed override handlers (see the pipeline in `middleware.ts`), so it covers
 * both the override-produced `/api/embed/...` urls and the embed endpoints
 * called directly (e.g. `EmbedApi`, `embedApi`).
 *
 * The slot's position in the pipeline is fixed, so this only needs to run before
 * the first embed request — assigning the same handler again is a harmless
 * no-op.
 */
export const setupEmbedPreviewRewrite = () => {
  PLUGIN_API.onBeforeRequestHandlers.rewriteEmbedPreviewUrl =
    rewriteEmbedPreviewUrl;
};

/**
 * Registers a request interceptor that transforms standard API requests
 * into guest embeds API requests.
 */
export const overrideRequestsForGuestEmbeds = () => {
  setupEmbedPreviewRewrite();

  PLUGIN_API.onBeforeRequestHandlers.overrideRequestsForGuestEmbeds = (data) =>
    overrideRequests({
      ...data,
      embedType: "guest",
    });
};

/**
 * Registers a request interceptor that transforms standard API requests
 * into public or static embeds API requests.
 */
export const overrideRequestsForPublicOrStaticEmbeds = (
  embedType: "static" | "public",
) => {
  PLUGIN_API.onBeforeRequestHandlers.overrideRequestsForPublicEmbeds = (data) =>
    overrideRequests({
      ...data,
      embedType,
    });
};
