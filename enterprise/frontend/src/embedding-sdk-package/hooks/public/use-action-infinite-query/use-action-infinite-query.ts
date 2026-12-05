import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";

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
    /** `false` reads nothing, and isn't loading. */
    enabled: boolean;
    /** The public hook that reads, which the errors name. */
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

const getPageKey = (entityId: string, params: object) =>
  stableStringifyQuery([entityId, params]);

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

/**
 * `nextParams`, or `null` when there are none or they are a listed page's:
 * the same parameters give the same page, so reading on could only loop.
 */
function getUnlistedParams<TParams extends object>(
  entityId: string,
  listedParams: readonly TParams[],
  nextParams: TParams | null | undefined,
): TParams | null {
  if (nextParams === null || nextParams === undefined) {
    return null;
  }

  const nextKey = getPageKey(entityId, nextParams);
  const isListed = listedParams.some(
    (params) => getPageKey(entityId, params) === nextKey,
  );
  return isListed ? null : nextParams;
}

const isSamePages = (entityId: string, pages: object[], otherPages: object[]) =>
  pages.length === otherPages.length &&
  pages.every(
    (params, index) =>
      getPageKey(entityId, params) === getPageKey(entityId, otherPages[index]),
  );

const NO_PAGES: HttpActionReadSnapshot[] = [];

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

  const {
    state: {
      internalProps: { reduxStore },
    },
  } = useMetabaseProviderPropsStore();
  const bundle = getEmbeddingSdkBundle();
  const loginStatus = useLazySelector(bundle?.getLoginStatus);
  const queryHttpAction = bundle?.queryHttpAction;
  const getReadSelector = bundle?.getHttpActionReadSelector;

  // Kept per action and first page's parameters, so that an inline definition
  // or parameters object doesn't start again on every render.
  const key = getPageKey(definition.entityId, params);
  const [list, setList] = useState({
    key,
    definition,
    pageParams: [params],
  });
  // The refetch that is reading the pages again, if any.
  const [refetching, setRefetching] = useState<number | null>(null);
  // The failed page that `fetchNextPage` is reading again, by page key.
  const [rereadingKey, setRereadingKey] = useState<string | null>(null);
  if (list.key !== key) {
    setList({ key, definition, pageParams: [params] });
    setRefetching(null);
    setRereadingKey(null);
  }

  const reader = useMemo(
    () =>
      reduxStore === null ||
      reduxStore === undefined ||
      queryHttpAction === undefined ||
      getReadSelector === undefined
        ? null
        : {
            start: queryHttpAction(reduxStore),
            select: getReadSelector,
            store: reduxStore,
          },
    [getReadSelector, queryHttpAction, reduxStore],
  );

  const pagesSelector = useMemo(
    () =>
      reader === null
        ? null
        : selectPages(
            list.pageParams.map((pageParams) =>
              reader.select({
                definition: list.definition,
                parameters: pageParams,
              }),
            ),
          ),
    [list, reader],
  );
  const snapshots = useLazySelector(pagesSelector) ?? NO_PAGES;

  const isReady = enabled && loginStatus?.status === "success";

  // One read per page held, by page key, so that each page's entry stays in
  // the store while this reader shows it.
  const heldReadsRef = useRef(new Map<string, QueryHttpActionResult>());
  // Counts refetches, and moves on when the first page's parameters change or
  // the reader unmounts, so that a refetch that is no longer the latest stops.
  const refetchCountRef = useRef(0);

  const startRead = useCallback(
    (pageParams: Params, options: ReadOptions = {}) =>
      reader === null
        ? null
        : reader.start({
            definition: list.definition,
            parameters: pageParams,
            ...options,
          }),
    [list.definition, reader],
  );

  const holdRead = useCallback(
    (pageKey: string, read: QueryHttpActionResult) => {
      const heldReads = heldReadsRef.current;
      const held = heldReads.get(pageKey);
      heldReads.set(pageKey, read);
      held?.release();
    },
    [],
  );

  useEffect(() => {
    const heldReads = heldReadsRef.current;
    const wanted = new Map(
      (isReady ? list.pageParams : []).map((pageParams) => [
        getPageKey(list.definition.entityId, pageParams),
        pageParams,
      ]),
    );

    heldReads.forEach((read, pageKey) => {
      if (!wanted.has(pageKey)) {
        read.release();
        heldReads.delete(pageKey);
      }
    });
    wanted.forEach((pageParams, pageKey) => {
      const read = heldReads.has(pageKey) ? null : startRead(pageParams);
      if (read !== null) {
        heldReads.set(pageKey, read);
      }
    });
  }, [isReady, list, startRead]);

  useEffect(() => {
    const heldReads = heldReadsRef.current;
    return () => {
      heldReads.forEach((read) => read.release());
      heldReads.clear();
    };
  }, []);

  useEffect(
    () => () => {
      refetchCountRef.current += 1;
    },
    [list.key],
  );

  const loadedPages = useMemo(() => getLoadedPages(snapshots), [snapshots]);
  const pages = useMemo(
    () =>
      loadedPages.map(
        // The body is the action's result, which the schema entry describes;
        // the server checks the action.
        ({ result }) => result as Page,
      ),
    [loadedPages],
  );

  // A page that failed is the next page, even one that still shows an earlier
  // result: a failed read keeps the data of the read before it. It stays the
  // next page while `fetchNextPage` reads it again, so that another call joins
  // that read. Any other page that loads, such as one whose entry expired, is
  // not the next page.
  const failedIndex = snapshots.findIndex(({ error }) => error !== undefined);
  const hasFailedPage = failedIndex !== -1;
  const unsettledIndex = snapshots.findIndex(
    ({ error, isFetching }, index) =>
      error !== undefined ||
      (isFetching &&
        getPageKey(list.definition.entityId, list.pageParams[index]) ===
          rereadingKey),
  );
  const nextIndex = unsettledIndex === -1 ? pages.length : unsettledIndex;

  const getNextPageParams = (): Params | null => {
    const lastPage = pages.at(-1);
    if (lastPage === undefined) {
      return null;
    }

    // A page that failed or is read again, or else one that hasn't arrived, is
    // the next page.
    const listedNextParams = list.pageParams[nextIndex];
    if (listedNextParams !== undefined) {
      return listedNextParams;
    }

    return getUnlistedParams(
      list.definition.entityId,
      list.pageParams,
      getNextParams(lastPage, pages),
    );
  };
  const nextParams = getNextPageParams();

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
    refetching,
    startRead,
  });

  const fetchNextPage = useCallback(async () => {
    const {
      failedIndex,
      isReady,
      list,
      nextIndex,
      nextParams,
      refetching,
      startRead,
    } = latest.current;
    if (!isReady || refetching !== null || nextParams === null) {
      return;
    }

    const pageKey = getPageKey(list.definition.entityId, nextParams);
    const isListed = nextIndex < list.pageParams.length;
    const hasFailed = nextIndex === failedIndex;
    const held = heldReadsRef.current.get(pageKey);
    const read = held === undefined || hasFailed ? startRead(nextParams) : held;

    if (read === null) {
      return;
    }
    if (read !== held) {
      holdRead(pageKey, read);
    }
    if (hasFailed) {
      setRereadingKey(pageKey);
    }
    if (!isListed) {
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
  }, [holdRead, latest]);

  const refetch = useCallback(
    async ({ fresh }: RefetchActionQueryOptions = {}) => {
      const { getNextParams, isReady, list, reader, startRead } =
        latest.current;
      if (!isReady || reader === null) {
        return;
      }

      refetchCountRef.current += 1;
      const refetchId = refetchCountRef.current;
      const readParams: Params[] = [];
      const readPages: Page[] = [];
      const reads = new Map<string, QueryHttpActionResult>();
      setRefetching(refetchId);

      try {
        let pageParams: Params | null = list.pageParams[0];

        while (
          pageParams !== null &&
          readParams.length < list.pageParams.length
        ) {
          const read = startRead(pageParams, { fresh, skipMemory: true });
          if (read === null) {
            return;
          }
          reads.set(getPageKey(list.definition.entityId, pageParams), read);
          await read.promise;
          if (refetchId !== refetchCountRef.current) {
            return;
          }

          readParams.push(pageParams);
          const { data, error } = reader.select({
            definition: list.definition,
            parameters: pageParams,
          })(reader.store.getState());
          if (data === null || error !== undefined) {
            break;
          }
          // The body is the action's result, which the schema entry
          // describes; the server checks the action.
          const page = data.result as Page;
          readPages.push(page);
          pageParams = getUnlistedParams(
            list.definition.entityId,
            readParams,
            getNextParams(page, readPages),
          );
        }

        // Hand each read page to the list, so that it isn't read once more.
        reads.forEach((read, pageKey) => {
          if (!heldReadsRef.current.has(pageKey)) {
            heldReadsRef.current.set(pageKey, read);
            reads.delete(pageKey);
          }
        });
        // The same list when it read the same pages, so that the pages'
        // selector and the effect that holds their reads don't start again.
        setList((current) =>
          current.key === list.key &&
          !isSamePages(list.definition.entityId, current.pageParams, readParams)
            ? { ...current, pageParams: readParams }
            : current,
        );
      } finally {
        reads.forEach((read) => read.release());
        setRefetching((current) => (current === refetchId ? null : current));
      }
    },
    [latest],
  );

  const hasNextPage = nextParams !== null;
  const isReadingPage = snapshots.some(({ isFetching }) => isFetching);
  const pageError = hasFailedPage ? snapshots[failedIndex].error : undefined;
  const canReadNextPageByItself =
    pageLimit !== null &&
    pages.length < pageLimit &&
    isReady &&
    refetching === null &&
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
    isFetching: refetching !== null || isReadingPage,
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
 * loading.
 *
 * With `fetchAllPages`, it reads each next page by itself as soon as the one
 * before it arrives, until a page fails or `pages` holds the page limit.
 * With or without it, a list ends at a page whose parameters repeat those of
 * a page in it.
 *
 * The server reuses results too, so a later page can be older than one read
 * before it. An item that moved between pages can then show twice, or not at
 * all, until the TTL ends. `fetchedAt` is the oldest page's.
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
