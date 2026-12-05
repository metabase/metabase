import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";
import _ from "underscore";

import type {
  HttpActionReadSnapshot,
  QueryHttpActionParams,
  QueryHttpActionResult,
} from "embedding-sdk-bundle/lib/query-http-action";
import type { SdkStoreState } from "embedding-sdk-bundle/store/types";
import { useLazySelector } from "embedding-sdk-package/hooks/private/use-lazy-selector";
import { useMetabaseProviderPropsStore } from "embedding-sdk-package/lib/provider-props-store";

import type {
  CachedHttpActionDefinition,
  RefetchActionQueryOptions,
} from "../use-action-query/types";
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
  FetchAllPagesOption,
  UseActionInfiniteQuery,
  UseActionInfiniteQueryOptions,
  UseActionInfiniteQueryResult,
} from "./types";

type ReadOptions = Pick<QueryHttpActionParams, "fresh" | "skipMemory">;

type ReadSelector<T> = (state: SdkStoreState) => T;

type LoadedPage = NonNullable<HttpActionReadSnapshot["data"]>;

type ReadHookName = "useActionQuery" | "useActionInfiniteQuery";

type HttpActionPagesOptions<TDefinition extends CachedHttpActionDefinition> =
  UseActionInfiniteQueryOptions<TDefinition> & {
    enabled: boolean;
    hookName: ReadHookName;
  };

const getNoQueryHttpActionError = (
  hookName: ReadHookName,
): ActionExecuteError => ({
  data: {
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- developer-facing error
    message: `This Metabase instance can't run ${hookName}. Upgrade it, or run the action with useAction.`,
  },
  isCancelled: false,
});

function checkCached(definition: HttpActionDefinition, hookName: ReadHookName) {
  if (definition.cache === undefined) {
    throw new Error(
      `The HTTP action "${definition.name}" has no cache, so ${hookName} can't read it. Run it with useAction.`,
    );
  }
}

// A third of the per-user upstream budget of 60 calls a minute, so that an app
// with two such lists stays within it on a cold cache.
const DEFAULT_PAGE_LIMIT = 20;

/** How many pages `fetchAllPages` reads by itself, or `null` when it is off. */
function getPageLimit(
  fetchAllPages: FetchAllPagesOption | undefined,
): number | null {
  if (fetchAllPages === undefined || fetchAllPages === false) {
    return null;
  }
  if (fetchAllPages === true) {
    return DEFAULT_PAGE_LIMIT;
  }

  const { pageLimit } = fetchAllPages;
  if (!Number.isInteger(pageLimit) || pageLimit < 1) {
    throw new Error(
      "useActionInfiniteQuery: fetchAllPages.pageLimit must be a whole number of at least 1.",
    );
  }
  return pageLimit;
}

const getPageKey = (entityId: string, params: object) =>
  stableStringifyQuery([entityId, params]);

const getPageKeys = (entityId: string, pageParams: readonly object[]) =>
  pageParams.map((params) => getPageKey(entityId, params));

/**
 * `nextParams`, or `null` when there are none or they are a listed page's:
 * the same parameters give the same page, so reading on could only loop.
 */
const getUnlistedParams = <TParams extends object>(
  entityId: string,
  listedKeys: string[],
  nextParams: TParams | null | undefined,
): TParams | null =>
  nextParams === null ||
  nextParams === undefined ||
  listedKeys.includes(getPageKey(entityId, nextParams))
    ? null
    : nextParams;

const NO_PAGES: HttpActionReadSnapshot[] = [];

const NO_PARAMS: readonly never[] = [];

/** Selects each page's snapshot, in the same array until one of them changes. */
function selectPages(
  selectors: ReadSelector<HttpActionReadSnapshot>[],
): ReadSelector<HttpActionReadSnapshot[]> {
  let last = NO_PAGES;

  return (state) => {
    const next = selectors.map((select) => select(state));
    const isUnchanged =
      next.length === last.length &&
      next.every((snapshot, index) => snapshot === last[index]);

    if (!isUnchanged) {
      last = next;
    }
    return last;
  };
}

/** The pages up to the first one that hasn't arrived. */
function getLoadedPages(snapshots: HttpActionReadSnapshot[]): LoadedPage[] {
  const firstUnloaded = snapshots.findIndex(({ data }) => data === null);
  const loaded =
    firstUnloaded === -1 ? snapshots : snapshots.slice(0, firstUnloaded);

  return loaded.flatMap(({ data }) => (data === null ? [] : [data]));
}

/** The bundle's read functions on the app's store, or `null` when the bundle has none. */
function useHttpActionReader() {
  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();
  const bundle = getEmbeddingSdkBundle();
  const loginStatus = useLazySelector(bundle?.getLoginStatus);
  const queryHttpAction = bundle?.queryHttpAction;
  const select = bundle?.getHttpActionReadSelector;

  const reader = useMemo(
    () =>
      reduxStore === null ||
      reduxStore === undefined ||
      queryHttpAction === undefined ||
      select === undefined
        ? null
        : { start: queryHttpAction(reduxStore), select, store: reduxStore },
    [queryHttpAction, reduxStore, select],
  );

  return { reader, isLoggedIn: loginStatus?.status === "success" };
}

/**
 * Holds one read per page of `wantedParams`, so that each page's entry stays
 * in the store while the reader shows it, and releases the others. `hold`
 * holds another read of a page, and releases the read it replaces.
 */
function useHeldReads<TParams extends object>(
  entityId: string,
  wantedParams: readonly TParams[],
  startRead: (params: TParams) => QueryHttpActionResult | null,
) {
  const heldReadsRef = useRef(new Map<string, QueryHttpActionResult>());

  useEffect(() => {
    const heldReads = heldReadsRef.current;
    const wanted = new Map(
      wantedParams.map((params) => [getPageKey(entityId, params), params]),
    );

    heldReads.forEach((read, pageKey) => {
      if (!wanted.has(pageKey)) {
        read.release();
        heldReads.delete(pageKey);
      }
    });
    wanted.forEach((params, pageKey) => {
      const read = heldReads.has(pageKey) ? null : startRead(params);
      if (read !== null) {
        heldReads.set(pageKey, read);
      }
    });
  }, [entityId, startRead, wantedParams]);

  useEffect(() => {
    const heldReads = heldReadsRef.current;
    return () => {
      heldReads.forEach((read) => read.release());
      heldReads.clear();
    };
  }, []);

  return useMemo(
    () => ({
      get: (pageKey: string) => heldReadsRef.current.get(pageKey),
      hold: (pageKey: string, read: QueryHttpActionResult) => {
        const held = heldReadsRef.current.get(pageKey);
        if (read !== held) {
          heldReadsRef.current.set(pageKey, read);
          held?.release();
        }
      },
    }),
    [],
  );
}

/**
 * The read path of `useActionInfiniteQuery`, and of `useActionQuery`, which
 * is its one-page case: a `getNextParams` that always gives `null`.
 */
export function useHttpActionPages<
  TDefinition extends CachedHttpActionDefinition,
>(
  definition: TDefinition,
  {
    params,
    getNextParams,
    enabled,
    fetchAllPages,
    hookName,
  }: HttpActionPagesOptions<TDefinition>,
): UseActionInfiniteQueryResult<TDefinition> {
  type Params = HttpActionParameters<TDefinition["parameters"]>;
  type Page = HttpActionResult<TDefinition["result"]>;

  checkCached(definition, hookName);
  const pageLimit = getPageLimit(fetchAllPages);
  const { reader, isLoggedIn } = useHttpActionReader();
  const isReady = enabled && isLoggedIn;

  // Kept per action and first page's parameters, so that an inline definition
  // or parameters object doesn't start again on every render.
  const key = getPageKey(definition.entityId, params);
  const [list, setList] = useState({ key, definition, pageParams: [params] });
  const [refetchId, setRefetchId] = useState<number | null>(null);
  // The failed page that `fetchNextPage` is reading again, by page key.
  const [rereadingKey, setRereadingKey] = useState<string | null>(null);
  if (list.key !== key) {
    setList({ key, definition, pageParams: [params] });
    setRefetchId(null);
    setRereadingKey(null);
  }
  const { entityId } = list.definition;

  const pagesSelector = useMemo(
    () =>
      reader === null
        ? null
        : selectPages(
            list.pageParams.map((parameters) =>
              reader.select({ definition: list.definition, parameters }),
            ),
          ),
    [list, reader],
  );
  const snapshots = useLazySelector(pagesSelector) ?? NO_PAGES;

  const startRead = useCallback(
    (parameters: Params, options: ReadOptions = {}) =>
      reader === null
        ? null
        : reader.start({ definition: list.definition, parameters, ...options }),
    [list.definition, reader],
  );
  const heldReads = useHeldReads(
    entityId,
    isReady ? list.pageParams : NO_PARAMS,
    startRead,
  );

  // Counts refetches, and moves on when the first page's parameters change or
  // the reader unmounts, so that a refetch that is no longer the latest stops.
  const refetchCountRef = useRef(0);
  useEffect(
    () => () => {
      refetchCountRef.current += 1;
    },
    [list.key],
  );

  const loadedPages = useMemo(() => getLoadedPages(snapshots), [snapshots]);
  const pages = useMemo(
    // The schema entry describes the action's result; the server checks the action.
    () => loadedPages.map(({ result }) => result as Page),
    [loadedPages],
  );

  // A page that failed is the next page, even one that still shows an earlier
  // result: a failed read keeps the data of the read before it. It stays the
  // next page while `fetchNextPage` reads it again, so that another call joins
  // that read. Any other page that loads, such as one whose entry expired, is
  // not the next page.
  const pageKeys = getPageKeys(entityId, list.pageParams);
  const failedIndex = snapshots.findIndex(({ error }) => error !== undefined);
  const unsettledIndex = snapshots.findIndex(
    ({ error, isFetching }, index) =>
      error !== undefined || (isFetching && pageKeys[index] === rereadingKey),
  );
  const nextIndex = unsettledIndex === -1 ? pages.length : unsettledIndex;
  const lastPage = pages.at(-1);
  let nextParams: Params | null = null;
  if (lastPage !== undefined) {
    nextParams =
      nextIndex < list.pageParams.length
        ? list.pageParams[nextIndex]
        : getUnlistedParams(entityId, pageKeys, getNextParams(lastPage, pages));
  }

  // What the callbacks read, as of the last render, so that they stay the same
  // functions while an app passes `getNextParams` inline, as most do.
  const latest = useLatest({
    failedIndex,
    getNextParams,
    isReady,
    list,
    nextIndex,
    nextParams,
    reader,
    refetchId,
    startRead,
  });

  const fetchNextPage = useCallback(async () => {
    const {
      failedIndex,
      isReady,
      list,
      nextIndex,
      nextParams,
      refetchId,
      startRead,
    } = latest.current;
    if (!isReady || refetchId !== null || nextParams === null) {
      return;
    }

    const pageKey = getPageKey(list.definition.entityId, nextParams);
    const hasFailed = nextIndex === failedIndex;
    const held = heldReads.get(pageKey);
    const read = held === undefined || hasFailed ? startRead(nextParams) : held;
    if (read === null) {
      return;
    }
    heldReads.hold(pageKey, read);
    if (hasFailed) {
      setRereadingKey(pageKey);
    }
    if (nextIndex === list.pageParams.length) {
      // A second call in the same event finds the page listed by the first.
      setList((current) =>
        current.key === list.key && current.pageParams.length === nextIndex
          ? { ...current, pageParams: [...current.pageParams, nextParams] }
          : current,
      );
    }

    await read.promise;
    if (hasFailed) {
      setRereadingKey((current) => (current === pageKey ? null : current));
    }
  }, [heldReads, latest]);

  const refetch = useCallback(
    async ({ fresh }: RefetchActionQueryOptions = {}) => {
      const { getNextParams, isReady, list, reader, startRead } =
        latest.current;
      if (!isReady || reader === null) {
        return;
      }

      const { entityId } = list.definition;
      refetchCountRef.current += 1;
      const refetchId = refetchCountRef.current;
      const readParams: Params[] = [];
      const readKeys: string[] = [];
      const readPages: Page[] = [];
      const reads = new Map<string, QueryHttpActionResult>();
      setRefetchId(refetchId);

      try {
        let pageParams: Params | null = list.pageParams[0];

        while (
          pageParams !== null &&
          readParams.length < list.pageParams.length
        ) {
          const pageKey = getPageKey(entityId, pageParams);
          const read = startRead(pageParams, { fresh, skipMemory: true });
          if (read === null) {
            return;
          }
          reads.set(pageKey, read);
          await read.promise;
          if (refetchId !== refetchCountRef.current) {
            return;
          }

          readParams.push(pageParams);
          readKeys.push(pageKey);
          const { data, error } = reader.select({
            definition: list.definition,
            parameters: pageParams,
          })(reader.store.getState());
          if (data === null || error !== undefined) {
            break;
          }
          // The schema entry describes the action's result; the server checks the action.
          const page = data.result as Page;
          readPages.push(page);
          pageParams = getUnlistedParams(
            entityId,
            readKeys,
            getNextParams(page, readPages),
          );
        }

        // Hand each read page to the list, so that it isn't read once more.
        reads.forEach((read, pageKey) => {
          if (heldReads.get(pageKey) === undefined) {
            heldReads.hold(pageKey, read);
            reads.delete(pageKey);
          }
        });
        // The same list when it read the same pages, so that the pages'
        // selector and the effect that holds their reads don't start again.
        setList((current) =>
          current.key === list.key &&
          !_.isEqual(getPageKeys(entityId, current.pageParams), readKeys)
            ? { ...current, pageParams: readParams }
            : current,
        );
      } finally {
        reads.forEach((read) => read.release());
        setRefetchId((current) => (current === refetchId ? null : current));
      }
    },
    [heldReads, latest],
  );

  const hasNextPage = nextParams !== null;
  const isReadingPage = snapshots.some(({ isFetching }) => isFetching);
  const hasFailedPage = failedIndex !== -1;
  const canReadNextPageByItself =
    pageLimit !== null &&
    pages.length < pageLimit &&
    isReady &&
    refetchId === null &&
    hasNextPage &&
    !isReadingPage &&
    !hasFailedPage;

  // `pages.length` too, as `fetchNextPage` stays the same function: a next page
  // that memory holds arrives in the render that lists it.
  useEffect(() => {
    if (canReadNextPageByItself) {
      fetchNextPage();
    }
  }, [canReadNextPageByItself, fetchNextPage, pages.length]);

  const pageError = hasFailedPage ? snapshots[failedIndex].error : undefined;
  const error = useMemo(() => {
    if (isReady && reader === null) {
      return getNoQueryHttpActionError(hookName);
    }
    return pageError === undefined ? null : toActionExecuteError(pageError);
  }, [hookName, isReady, pageError, reader]);

  const fetchedAt = useMemo(
    () =>
      loadedPages.length === 0
        ? null
        : new Date(Math.min(...loadedPages.map(({ fetchedAt }) => fetchedAt))),
    [loadedPages],
  );

  return {
    pages,
    hasNextPage,
    fetchNextPage,
    isLoading: enabled && pages.length === 0 && error === null,
    isFetching: refetchId !== null || isReadingPage,
    error,
    fetchedAt,
    refetch,
  };
}

/**
 * Reads an HTTP action that caches page after page: the first page on mount
 * and whenever `params` change, and each next page on `fetchNextPage`, with
 * the parameters `getNextParams` gives. Each page is kept and shared like a
 * `useActionQuery` read of the same parameters. While `enabled` is `false`, it
 * reads nothing, `fetchNextPage` and `refetch` do nothing, and it isn't
 * loading. With `fetchAllPages`, it reads each next page by itself as soon as
 * the one before it arrives, until a page fails or `pages` holds the page
 * limit.
 *
 * @function
 * @category useActionInfiniteQuery
 */
const useActionInfiniteQueryImpl = <
  TDefinition extends CachedHttpActionDefinition,
>(
  definition: TDefinition,
  options: UseActionInfiniteQueryOptions<TDefinition>,
): UseActionInfiniteQueryResult<TDefinition> =>
  useHttpActionPages(definition, {
    ...options,
    enabled: options.enabled ?? true,
    hookName: "useActionInfiniteQuery",
  });

/** @notExported UseActionInfiniteQuery */
export const useActionInfiniteQuery: UseActionInfiniteQuery =
  useActionInfiniteQueryImpl;
