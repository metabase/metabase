import { useCallback, useEffect, useMemo, useState } from "react";
import { useLatest } from "react-use";

import type {
  HttpActionReadSnapshot,
  HttpActionReadTarget,
  QueryHttpActionResult,
} from "embedding-sdk-bundle/lib/query-http-action";
import type { SdkStore, SdkStoreState } from "embedding-sdk-bundle/store/types";
import { useLazySelector } from "embedding-sdk-package/hooks/private/use-lazy-selector";
import { useMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";

import { toActionExecuteError } from "../use-action/lib/to-action-execute-error";
import type {
  ActionExecuteError,
  HttpActionDefinition,
  HttpActionParameters,
  HttpActionResult,
} from "../use-action/types";
import { getEmbeddingSdkBundle } from "../use-metabase-query/bundle";
import { stableStringifyQuery } from "../use-metabase-query/stable-query-key";

import type {
  CachedHttpActionDefinition,
  RefetchActionQueryOptions,
  UseActionQuery,
  UseActionQueryOptions,
  UseActionQueryResult,
} from "./types";

type ReadHookName = "useActionQuery" | "useActionInfiniteQuery";

export function checkCached(
  definition: HttpActionDefinition,
  hookName: ReadHookName,
) {
  if (definition.cache === undefined) {
    throw new Error(
      `The HTTP action "${definition.name}" has no cache, so ${hookName} can't read it. Run it with useAction.`,
    );
  }
}

/**
 * A read hook's read of `target`, through the bundle's `start` and `select`:
 * held while `enabled` and logged in, and started again when the action or
 * `target.parameters` change. `run` starts another read of the target with
 * `options`, such as a refetch, and lets it go once it settles.
 */
export function useHttpActionRead<TParams extends HttpActionReadTarget, TData>(
  hookName: ReadHookName,
  start:
    | ((store: SdkStore) => (params: TParams) => QueryHttpActionResult)
    | undefined,
  select:
    | ((
        target: NoInfer<TParams>,
      ) => (state: SdkStoreState) => HttpActionReadSnapshot<TData>)
    | undefined,
  target: NoInfer<TParams>,
  enabled: boolean,
) {
  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();
  const loginStatus = useLazySelector(getEmbeddingSdkBundle()?.getLoginStatus);
  const isReady = enabled && loginStatus?.status === "success";
  const reader = useMemo(
    () =>
      reduxStore === null ||
      reduxStore === undefined ||
      start === undefined ||
      select === undefined
        ? null
        : { start: start(reduxStore), select },
    [reduxStore, select, start],
  );

  // Kept per action and parameters, so that an inline definition or
  // parameters object doesn't start the read again on every render.
  const key = stableStringifyQuery([
    target.definition.entityId,
    target.parameters,
  ]);
  const [current, setCurrent] = useState({ key, target });
  if (current.key !== key) {
    setCurrent({ key, target });
  }

  const selector = useMemo(
    () => reader?.select(current.target) ?? null,
    [current, reader],
  );
  const snapshot = useLazySelector(selector);

  useEffect(() => {
    if (isReady && reader !== null) {
      return reader.start(current.target).release;
    }
  }, [current, isReady, reader]);

  const latest = useLatest({ current, isReady, reader });
  const run = useCallback(
    async (options: Partial<TParams>) => {
      const { current, isReady, reader } = latest.current;
      if (isReady && reader !== null) {
        const read = reader.start({ ...current.target, ...options });
        await read.promise;
        read.release();
      }
    },
    [latest],
  );

  const readError = snapshot?.error;
  const error = useMemo((): ActionExecuteError | null => {
    if (isReady && reader === null) {
      return {
        data: {
          // eslint-disable-next-line metabase/no-literal-metabase-strings -- developer-facing error
          message: `This Metabase instance can't run ${hookName}. Upgrade it, or run the action with useAction.`,
        },
        isCancelled: false,
      };
    }
    return readError === undefined ? null : toActionExecuteError(readError);
  }, [hookName, isReady, reader, readError]);

  return {
    data: snapshot?.data ?? null,
    error,
    isFetching: snapshot?.isFetching ?? false,
    run,
  };
}

/**
 * Reads an HTTP action that caches, on mount and whenever its parameters
 * change. Every reader of the same action and parameters in this app session
 * shows one result, which is served again while it is fresh, and equal reads
 * join the one in flight.
 *
 * @function
 * @category useActionQuery
 */
const useActionQueryImpl = <TDefinition extends CachedHttpActionDefinition>(
  definition: TDefinition,
  parameters: HttpActionParameters<TDefinition["parameters"]>,
  { enabled = true }: UseActionQueryOptions = {},
): UseActionQueryResult<TDefinition> => {
  checkCached(definition, "useActionQuery");
  const bundle = getEmbeddingSdkBundle();
  const { data, error, isFetching, run } = useHttpActionRead(
    "useActionQuery",
    bundle?.queryHttpAction,
    bundle?.getHttpActionReadSelector,
    { definition, parameters },
    enabled,
  );

  const refetch = useCallback(
    ({ fresh }: RefetchActionQueryOptions = {}) =>
      run({ fresh, skipMemory: true }),
    [run],
  );
  const fetchedAt = useMemo(
    () => (data === null ? null : new Date(data.fetchedAt)),
    [data],
  );

  return {
    // The schema entry describes the action's result; the server checks the action.
    data: (data?.result ?? null) as HttpActionResult<
      TDefinition["result"]
    > | null,
    error,
    isLoading: enabled && data === null && error === null,
    isFetching,
    fetchedAt,
    refetch,
  };
};

/** @notExported UseActionQuery */
export const useActionQuery: UseActionQuery = useActionQueryImpl;
