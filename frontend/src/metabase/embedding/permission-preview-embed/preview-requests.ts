/* eslint-disable metabase/no-literal-metabase-strings -- request header name */
import { getCurrentMetabaseInstanceUrl } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";
import type { OnBeforeRequestHandler } from "metabase/api/client";
import { matchPath } from "metabase/router";
import * as Urls from "metabase/urls";
import { getPathnameWithoutSubPath } from "metabase/utils/dom";
import { isObject } from "metabase-types/guards";

const TOKEN_HEADER = "X-Metabase-Preview-Token";
const READ_ONLY_ERROR_CODE = "preview-read-only";
const RECENTS_PATH = "/api/activity/recents";
// The metadata request counts too: when it fails first, the item's own request is cancelled.
const ITEM_API_ROUTES = [
  "/api/:model/:id",
  "/api/:model/:id/items",
  "/api/:model/:id/query_metadata",
];
const ITEM_TYPES_BY_API_MODEL = new Map([
  ["card", "question"],
  ["dashboard", "dashboard"],
  ["collection", "collection"],
]);

interface PreviewFetchHandlers {
  onWriteRefused: () => void;
  /** Called with the item (`question/12`) a request found not to exist. */
  onItemMissing: (item: string) => void;
}

let previewToken: string | null = null;

export function setPreviewToken(token: string) {
  previewToken = token;
}

export const addPreviewTokenHeader: OnBeforeRequestHandler = async () =>
  previewToken ? { headers: { [TOKEN_HEADER]: previewToken } } : undefined;

/**
 * Sends every `fetch` of this document without cookies, so API requests run
 * as the person, and tells the browser not to cache the responses. A request
 * that isn't a `fetch`, such as a plain image, still sends the admin's cookie.
 * Also tells `onWriteRefused` about each write the server refuses because a
 * preview is read-only, except the one that logs a recent item, which the
 * person never asked for. Also tells `onItemMissing` about items that don't
 * exist. Returns a function that undoes it.
 */
export function installPreviewFetch({
  onWriteRefused,
  onItemMissing,
}: PreviewFetchHandlers) {
  const originalFetch = window.fetch;

  window.fetch = async (input, init) => {
    const response = await originalFetch.call(window, input, {
      ...init,
      credentials: "omit",
      // The admin's page requests the same URLs. If the browser cached these
      // responses, going back to that page could show the person's data.
      cache: "no-store",
    });

    if (response.status === 404) {
      const item = getRequestedItem(input);

      if (item != null) {
        onItemMissing(item);
      }
    }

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

function getRequestedItem(input: RequestInfo | URL) {
  const path = getPathnameWithoutSubPath(
    getRequestPath(input),
    getCurrentMetabaseInstanceUrl(),
  );
  const params = ITEM_API_ROUTES.map((route) => matchPath(route, path)).find(
    (match) => match != null,
  )?.params;
  const type = ITEM_TYPES_BY_API_MODEL.get(params?.model ?? "");
  const id = Urls.extractEntityId(params?.id);

  return type != null && id != null ? `${type}/${id}` : null;
}

function isRecentsRequest(input: RequestInfo | URL) {
  return getRequestPath(input).endsWith(RECENTS_PATH);
}

function getRequestPath(input: RequestInfo | URL) {
  const url = input instanceof Request ? input.url : String(input);

  return new URL(url, window.location.origin).pathname;
}

// A refused query sends its code under `ex-data`.
function isReadOnlyRefusal(body: unknown) {
  return (
    isReadOnlyError(body) ||
    (isObject(body) && isReadOnlyError(body["ex-data"]))
  );
}

function isReadOnlyError(error: unknown) {
  return isObject(error) && error["error-code"] === READ_ONLY_ERROR_CODE;
}
