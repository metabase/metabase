import {
  useCallback,
  useEffect,
  useMemo,
  useState,
  useSyncExternalStore,
} from "react";

import type {
  HttpActionReadSnapshot,
  HttpActionReadWatch,
  QueryHttpActionParams,
} from "embedding-sdk-bundle/lib/query-http-action";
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

type ReadOptions = Pick<QueryHttpActionParams, "fresh" | "skipMemory">;

const NO_READ: HttpActionReadSnapshot = {
  data: null,
  error: undefined,
  isFetching: false,
};

const NO_WATCH: HttpActionReadWatch = {
  subscribe: () => () => undefined,
  getSnapshot: () => NO_READ,
};

type ReadHookName = "useActionQuery" | "useActionInfiniteQuery";

export const getNoQueryHttpActionError = (
  hookName: ReadHookName,
): ActionExecuteError => ({
  data: {
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- developer-facing error
    message: `This Metabase instance can't run ${hookName}. Upgrade it, or run the action with useAction.`,
  },
  isCancelled: false,
});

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

  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();
  const bundle = getEmbeddingSdkBundle();
  const loginStatus = useLazySelector(bundle?.getLoginStatus);
  const queryHttpAction = bundle?.queryHttpAction;
  const watchHttpAction = bundle?.watchHttpAction;

  // Kept per action and parameters, so that an inline definition or parameters
  // object doesn't start a read or a watch on every render.
  const key = stableStringifyQuery([definition.entityId, parameters]);
  const [target, setTarget] = useState({ key, definition, parameters });
  if (target.key !== key) {
    setTarget({ key, definition, parameters });
  }

  const watch = useMemo(
    () =>
      reduxStore === null ||
      reduxStore === undefined ||
      watchHttpAction === undefined
        ? NO_WATCH
        : watchHttpAction(reduxStore)({
            definition: target.definition,
            parameters: target.parameters,
          }),
    [reduxStore, target, watchHttpAction],
  );
  const snapshot = useSyncExternalStore(
    watch.subscribe,
    watch.getSnapshot,
    watch.getSnapshot,
  );

  const isReady = enabled && loginStatus?.status === "success";
  const isSupported =
    queryHttpAction !== undefined && watchHttpAction !== undefined;

  const startRead = useCallback(
    (options: ReadOptions) =>
      reduxStore === null ||
      reduxStore === undefined ||
      queryHttpAction === undefined
        ? null
        : queryHttpAction(reduxStore)({
            definition: target.definition,
            parameters: target.parameters,
            ...options,
          }),
    [queryHttpAction, reduxStore, target],
  );

  useEffect(() => {
    const read = isReady ? startRead({}) : null;
    return read?.release;
  }, [isReady, startRead]);

  const refetch = useCallback(
    async ({ fresh }: RefetchActionQueryOptions = {}) => {
      const read = isReady ? startRead({ fresh, skipMemory: true }) : null;

      if (read !== null) {
        await read.promise;
        read.release();
      }
    },
    [isReady, startRead],
  );

  const error = useMemo(() => {
    if (isReady && !isSupported) {
      return getNoQueryHttpActionError("useActionQuery");
    }

    return snapshot.error === undefined
      ? null
      : toActionExecuteError(snapshot.error);
  }, [isReady, isSupported, snapshot.error]);

  const fetchedAt = useMemo(
    () => (snapshot.data === null ? null : new Date(snapshot.data.fetchedAt)),
    [snapshot.data],
  );

  // The body is the action's result, which the schema entry describes; the
  // server checks the action.
  const data = (snapshot.data?.result ?? null) as HttpActionResult<
    TDefinition["result"]
  > | null;

  return {
    data,
    error,
    isLoading: enabled && data === null && error === null,
    isFetching: snapshot.isFetching,
    fetchedAt,
    refetch,
  };
};

/** @notExported UseActionQuery */
export const useActionQuery: UseActionQuery = useActionQueryImpl;
