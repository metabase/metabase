import { UnsecuredJWT } from "jose";

import type {
  EmbedResource,
  EmbedResourceType,
  EmbeddingParametersValues,
} from "../../types";

/**
 * Returns a token with `alg: none` and an empty signature. Only the `/api/preview_embed` routes accept it,
 * with the admin session as the authorization. The public embed routes refuse it.
 */
export function getUnsignedPreviewToken(
  resourceType: EmbedResourceType,
  resourceId: EmbedResource["id"],
  params: EmbeddingParametersValues,
  previewEmbeddingParams: EmbeddingParametersValues,
) {
  return new UnsecuredJWT({
    resource: { [resourceType]: Number(resourceId) },
    params,
    _embedding_params: previewEmbeddingParams,
  }).encode();
}
