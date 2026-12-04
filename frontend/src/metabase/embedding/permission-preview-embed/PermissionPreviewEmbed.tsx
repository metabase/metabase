import { useCallback, useEffect, useState } from "react";
import { t } from "ttag";

import { ComponentProvider } from "embedding-sdk-bundle/components/public/ComponentProvider";
import { getCurrentMetabaseInstanceUrl } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";
import { getItemFromPreviewContentPath } from "metabase/embedding/permission-preview/item";
import {
  createLocationMessage,
  createReadyMessage,
  isTokenMessage,
} from "metabase/embedding/permission-preview/messages";
import type { ResolvedColorScheme } from "metabase/utils/color-scheme";

import { PermissionPreviewEmbedContent } from "./PermissionPreviewEmbedContent";
import { ReadOnlyToast } from "./ReadOnlyToast";
import { installPreviewFetch, setPreviewToken } from "./preview-requests";

export function PermissionPreviewEmbed() {
  const [hasToken, setHasToken] = useState(false);
  const [colorScheme, setColorScheme] = useState<ResolvedColorScheme>("light");
  const [isToastOpen, setIsToastOpen] = useState(false);
  const [missingItem, setMissingItem] = useState<string | null>(null);
  const isOpenedDirectly = window.parent === window;

  useEffect(() => {
    if (isOpenedDirectly) {
      return;
    }

    function handleMessage(event: MessageEvent) {
      const isFromParent =
        event.origin === window.location.origin &&
        event.source === window.parent;

      if (isFromParent && isTokenMessage(event.data)) {
        setPreviewToken(event.data.token);
        setColorScheme(event.data.colorScheme);
        setHasToken(true);
      }
    }

    window.addEventListener("message", handleMessage);
    window.parent.postMessage(createReadyMessage(), window.location.origin);

    return () => window.removeEventListener("message", handleMessage);
  }, [isOpenedDirectly]);

  useEffect(
    () =>
      installPreviewFetch({
        onWriteRefused: () => setIsToastOpen(true),
        onItemMissing: setMissingItem,
      }),
    [],
  );

  const handleNavigate = useCallback((item: string) => {
    window.parent.postMessage(
      createLocationMessage(item),
      window.location.origin,
    );
  }, []);

  if (isOpenedDirectly) {
    return (
      <p>{t`Open this preview from the Preview access tab in the permissions settings.`}</p>
    );
  }

  if (!hasToken) {
    return null;
  }

  return (
    <ComponentProvider
      authConfig={{ metabaseInstanceUrl: getCurrentMetabaseInstanceUrl() }}
      allowConsoleLog={false}
      theme={{ preset: colorScheme }}
    >
      <PermissionPreviewEmbedContent
        initialItem={getItemFromPreviewContentPath(window.location.pathname)}
        missingItem={missingItem}
        onNavigate={handleNavigate}
      />
      {isToastOpen && <ReadOnlyToast onClose={() => setIsToastOpen(false)} />}
    </ComponentProvider>
  );
}
