import { useEffect, useState } from "react";
import { t } from "ttag";

import { ComponentProvider } from "embedding-sdk-bundle/components/public/ComponentProvider";
import { getCurrentMetabaseInstanceUrl } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";
import {
  getItemFromContentPath,
  parseItem,
} from "metabase/embedding/permission-preview/item";
import {
  createLocationMessage,
  createReadyMessage,
  isTokenMessage,
} from "metabase/embedding/permission-preview/messages";

import { PreviewContent } from "./PreviewContent";
import { ReadOnlyToast } from "./ReadOnlyToast";
import { installPreviewFetch, setPreviewToken } from "./preview-requests";

const TOAST_DURATION_MS = 4000;

export function PermissionPreviewFrame() {
  const [hasToken, setHasToken] = useState(false);
  const [isToastOpen, setIsToastOpen] = useState(false);
  const isOpenedDirectly = window.parent === window;
  const item = getItemFromContentPath(window.location.pathname);
  const isQuestion = parseItem(item) != null;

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
        setHasToken(true);
      }
    }

    window.addEventListener("message", handleMessage);
    window.parent.postMessage(createReadyMessage(), window.location.origin);

    return () => window.removeEventListener("message", handleMessage);
  }, [isOpenedDirectly]);

  useEffect(() => {
    if (hasToken && isQuestion) {
      window.parent.postMessage(
        createLocationMessage(item),
        window.location.origin,
      );
    }
  }, [hasToken, isQuestion, item]);

  useEffect(() => installPreviewFetch(() => setIsToastOpen(true)), []);

  useEffect(() => {
    if (!isToastOpen) {
      return;
    }
    const timeout = setTimeout(() => setIsToastOpen(false), TOAST_DURATION_MS);
    return () => clearTimeout(timeout);
  }, [isToastOpen]);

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
    >
      <PreviewContent item={item} />
      {isToastOpen && <ReadOnlyToast />}
    </ComponentProvider>
  );
}
