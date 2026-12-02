import type {
  EmbedResource,
  EmbedResourceType,
  EmbeddingParametersValues,
} from "../../types";

function encodeBase64Url(value: object) {
  const bytes = new TextEncoder().encode(JSON.stringify(value));
  return btoa(Array.from(bytes, (byte) => String.fromCharCode(byte)).join(""))
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

export function getPreviewToken(
  resourceType: EmbedResourceType,
  resourceId: EmbedResource["id"],
  params: EmbeddingParametersValues,
  previewEmbeddingParams: EmbeddingParametersValues,
) {
  const claims = {
    resource: { [resourceType]: Number(resourceId) },
    params,
    _embedding_params: previewEmbeddingParams,
  };
  return `${encodeBase64Url({ alg: "none" })}.${encodeBase64Url(claims)}.`;
}

export type GetPreviewToken = typeof getPreviewToken;
