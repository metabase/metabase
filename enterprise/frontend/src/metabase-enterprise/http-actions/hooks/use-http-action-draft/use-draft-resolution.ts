import { useMemo, useState } from "react";
import _ from "underscore";

import { skipToken } from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useResolveHttpActionQuery } from "metabase-enterprise/api";
import type {
  HttpActionDraft,
  ResolveHttpActionRequest,
} from "metabase-types/api";

import { getHttpActionSaveErrors } from "./errors";
import type { HttpActionErrors } from "./types";

const RESOLVE_DELAY_MS = 300;

/**
 * What `action`, an HTTP action that isn't saved, resolves to on the server, which checks it as a save would. It is
 * resolved again once it stops changing; an undefined `action` isn't resolved.
 *
 * - `resolved` is the last request it resolved to, which a refused resolve doesn't replace; undefined until it first
 *   resolves.
 * - `isCurrent` says whether `resolved` is what `action` as it is now resolves to.
 * - `error` is why `action` as it is now was refused, once it's been resolved.
 * - `errors` are those of the last resolve that finished, keyed as a save's are. They stay while the next resolve runs,
 *   so an error that is still true doesn't go away and come back.
 */
export function useDraftResolution(action: HttpActionDraft | undefined) {
  const request = useMemo<ResolveHttpActionRequest | undefined>(
    () => (action !== undefined ? { action } : undefined),
    [action],
  );
  const debouncedRequest = useDebouncedValue(request, RESOLVE_DELAY_MS);
  // RTK keeps `data` as the last success through a refused resolve and while the next draft resolves
  const { data, currentData, error, isFetching } = useResolveHttpActionQuery(
    debouncedRequest ?? skipToken,
  );
  const isRequestCurrent =
    request !== undefined &&
    !isFetching &&
    _.isEqual(debouncedRequest, request);
  const requestErrors = useMemo<HttpActionErrors>(
    () =>
      debouncedRequest !== undefined ? getHttpActionSaveErrors(error) : {},
    [debouncedRequest, error],
  );
  // a resolve that is running has no error yet
  const [errors, setErrors] = useState(requestErrors);
  if (!isFetching && errors !== requestErrors) {
    setErrors(requestErrors);
  }

  return {
    resolved: data,
    isCurrent: isRequestCurrent && currentData !== undefined,
    error: isRequestCurrent ? error : undefined,
    errors,
  };
}
