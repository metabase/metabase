import type { EmbeddingType } from "metabase-types/api";

export const STATIC_LEGACY_EMBEDDING_TYPE: EmbeddingType = "static-legacy";
export const GUEST_EMBED_EMBEDDING_TYPE: EmbeddingType = "guest-embed";

export const GUEST_CUSTOM_VIZ_PLUGIN_BASE_PATH =
  "/api/ee/custom-viz-plugin/guest";

/**
 * URL query param used to signal that a sub-flow (dashboard editing,
 * database connection, xray picker) was entered from the embedding setup
 * guide and should offer a "return to setup guide" affordance on completion.
 */
export const RETURN_TO_SETUP_GUIDE_PARAM = "returnToEmbeddingSetupGuide";

export const EMBEDDING_SECRET_PLACEHOLDER = "YOUR_EMBEDDING_SECRET";
export const SIGNED_EMBED_TOKEN_PLACEHOLDER = "YOUR_SIGNED_EMBED_TOKEN";
