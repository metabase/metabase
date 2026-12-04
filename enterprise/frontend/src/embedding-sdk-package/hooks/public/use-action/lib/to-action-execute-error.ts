// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- reuse the shared abort/status error helpers rather than re-implementing them
import { getErrorStatus, isAbortError } from "metabase/api/client/errors";
// eslint-disable-next-line metabase/no-external-references-for-sdk-package-code -- reuse the shared object guard to read the kebab-case keys of an error body
import { isObject } from "metabase-types/guards";

import type { ActionExecuteError } from "../types";

/**
 * Adapter at the public-API boundary: takes whatever the underlying network
 * client throws (`api.request`'s wrapped response body, a native `Error`
 * from a transport failure, anything else) and produces a clean
 * `ActionExecuteError`. The public type must NOT leak the internal shape
 * (`via`, `cause`, `trace`, etc.) — this helper drops it.
 *
 * `status` is omitted when no HTTP response was received (transport-layer
 * failure, native `Error`, or anything that doesn't carry a numeric
 * `status` field). `isCancelled` is `true` for `AbortError`/`DOMException`
 * aborts so consumers can ignore user-cancelled actions without inspecting
 * the message.
 */
export const toActionExecuteError = (error: unknown): ActionExecuteError => {
  const isAbort = isAbortError(error);
  const status = getErrorStatus(error);

  if (status !== undefined) {
    // Unjustified type cast. FIXME
    const { data, isCancelled } = error as {
      data?: unknown;
      isCancelled?: unknown;
    };
    // Most JSON error bodies are `{ message: "..." }`, but some endpoints
    // (e.g. Metabase's "Not found.") return a plain string body — fall back
    // to that so consumers always have a human-readable diagnostic.
    const message =
      typeof data === "string"
        ? data
        : // Unjustified type cast. FIXME
          typeof (data as { message?: unknown })?.message === "string"
          ? // Unjustified type cast. FIXME
            (data as { message: string }).message
          : undefined;
    // The execute endpoint may also include an `errors` map keyed by
    // parameter slug (`{ <slug>: <message> }`), or an empty `{}` for
    // whole-request failures. Pass it through when present and well-shaped.
    const rawErrors = (data as { errors?: unknown })?.errors;
    const errors =
      rawErrors != null &&
      typeof rawErrors === "object" &&
      !Array.isArray(rawErrors)
        ? // Unjustified type cast. FIXME
          (rawErrors as Record<string, string>)
        : undefined;
    const errorCode = isObject(data) ? data["error-code"] : undefined;
    const upstreamStatus = isObject(data) ? data["upstream-status"] : undefined;
    const retryAfter = getRetryAfterSeconds(error);

    return {
      status,
      data: {
        message,
        ...(errors ? { errors } : {}),
        ...(typeof errorCode === "string" ? { errorCode } : {}),
        ...(typeof upstreamStatus === "number" ? { upstreamStatus } : {}),
      },
      isCancelled: isAbort || Boolean(isCancelled),
      ...(retryAfter !== undefined ? { retryAfter } : {}),
    };
  }

  return {
    data: { message: error instanceof Error ? error.message : String(error) },
    isCancelled: isAbort,
  };
};

/**
 * The seconds of the response's `Retry-After`, which the client keeps with the
 * error of a raw request. Metabase sends seconds, never an HTTP date.
 */
function getRetryAfterSeconds(error: unknown): number | undefined {
  const headers = isObject(error) ? error.headers : undefined;
  const retryAfter = isObject(headers) ? headers["retry-after"] : undefined;

  return typeof retryAfter === "string" && /^\d+$/.test(retryAfter)
    ? Number(retryAfter)
    : undefined;
}
