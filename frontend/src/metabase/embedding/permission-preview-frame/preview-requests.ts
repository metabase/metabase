/* eslint-disable metabase/no-literal-metabase-strings -- request header name */
import type { OnBeforeRequestHandler } from "metabase/api/client";
import { isObject } from "metabase-types/guards";

const TOKEN_HEADER = "X-Metabase-Preview-Token";
const READ_ONLY_ERROR_CODE = "preview-read-only";
const RECENTS_PATH = "/api/activity/recents";

let previewToken: string | null = null;

export function setPreviewToken(token: string) {
  previewToken = token;
}

export const addPreviewTokenHeader: OnBeforeRequestHandler = async () =>
  previewToken ? { headers: { [TOKEN_HEADER]: previewToken } } : undefined;

/**
 * Sends every `fetch` of this document without cookies, so a request only ever
 * runs as the person, and tells `onWriteRefused` about each write the server
 * refuses because a preview is read-only, except the one that logs a recent
 * item, which the person never asked for. Returns a function that undoes it.
 */
export function installPreviewFetch(onWriteRefused: () => void) {
  const originalFetch = window.fetch;

  window.fetch = async (input, init) => {
    const response = await originalFetch.call(window, input, {
      ...init,
      credentials: "omit",
    });

    if (response.status === 403 && !isRecentsRequest(input)) {
      const body: unknown = await response
        .clone()
        .json()
        .catch(() => null);

      if (isReadOnlyRefusal(body)) {
        onWriteRefused();
      }
    }

    return response;
  };

  return () => {
    window.fetch = originalFetch;
  };
}

function isRecentsRequest(input: RequestInfo | URL) {
  const url = input instanceof Request ? input.url : String(input);

  return new URL(url, window.location.origin).pathname.endsWith(RECENTS_PATH);
}

function isReadOnlyRefusal(body: unknown) {
  return isObject(body) && body["error-code"] === READ_ONLY_ERROR_CODE;
}
