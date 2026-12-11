import { createRoot } from "react-dom/client";

import { PLUGIN_API } from "metabase/api/client";
import {
  EMBEDDING_SDK_CONFIG,
  EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG,
} from "metabase/embedding-sdk/config";
import { applyDocumentLocales } from "metabase/utils/boot-locale";

import { PermissionPreviewEmbed } from "./PermissionPreviewEmbed";
import { addPreviewTokenHeader } from "./preview-requests";

export function startEmbed() {
  EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;
  EMBEDDING_SDK_CONFIG.isPermissionPreview = true;
  EMBEDDING_SDK_IFRAME_EMBEDDING_CONFIG.useExistingUserSession = true;
  PLUGIN_API.onBeforeRequestHandlers.setEmbeddingRequestAuthHeaders =
    addPreviewTokenHeader;

  renderEmbed();
}

async function renderEmbed() {
  await applyDocumentLocales();

  const rootElement = document.getElementById("root");

  if (!rootElement) {
    throw new Error("no #root element found on the permission preview embed");
  }

  createRoot(rootElement).render(<PermissionPreviewEmbed />);
}
