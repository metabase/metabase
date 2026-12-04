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

const getPageKey = (entityId: string, params: object) =>
  stableStringifyQuery([entityId, params]);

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
    hookName,
  }: HttpActionPagesOptions<TDefinition>,
): UseActionInfiniteQueryResult<TDefinition> {
  type Params = HttpActionParameters<TDefinition["parameters"]>;
  type Page = HttpActionResult<TDefinition["result"]>;

  checkCached(definition, hookName);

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
  if (list.key !== key) {
    setList({ key, definition, pageParams: [params] });
    setRefetching(null);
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

  const getNextPageParams = (): Params | null => {
    const lastPage = pages.at(-1);
    if (lastPage === undefined) {
      return null;
    }

    // A page that is loading, or failed, is the next page.
    const listedNextParams = list.pageParams[pages.length];
    if (listedNextParams !== undefined) {
      return listedNextParams;
    }

    return getNextParams(lastPage, pages) ?? null;
  };
  const nextParams = getNextPageParams();

  // What the callbacks read, as of the last render, so that they stay the same
  // functions while an app passes `getNextParams` inline, as most do.
  const latest = useLatest({
    getNextParams,
    isReady,
    list,
    nextParams,
    pages,
    reader,
    refetching,
    snapshots,
    startRead,
  });

  const fetchNextPage = useCallback(async () => {
    const {
      isReady,
      list,
      nextParams,
      pages,
      refetching,
      snapshots,
      startRead,
    } = latest.current;
    if (!isReady || refetching !== null || nextParams === null) {
      return;
    }

    const loadedCount = pages.length;
    const pageKey = getPageKey(list.definition.entityId, nextParams);
    const isListed = loadedCount < list.pageParams.length;
    const hasFailed = isListed && snapshots[loadedCount]?.error !== undefined;
    const held = heldReadsRef.current.get(pageKey);
    const read = held === undefined || hasFailed ? startRead(nextParams) : held;

    if (read === null) {
      return;
    }
    if (read !== held) {
      holdRead(pageKey, read);
    }
    if (!isListed) {
      // A second call in the same event finds the page listed by the first.
      setList((current) =>
        current.key === list.key && current.pageParams.length === loadedCount
          ? { ...current, pageParams: [...current.pageParams, nextParams] }
          : current,
      );
    }

    await read.promise;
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
          const pageKey = getPageKey(list.definition.entityId, pageParams);
          // `getNextParams` may give a page's parameters again.
          reads.get(pageKey)?.release();
          reads.set(pageKey, read);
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
          pageParams = getNextParams(page, readPages) ?? null;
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

  const pageError = snapshots.find(({ error }) => error !== undefined)?.error;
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
    hasNextPage: nextParams !== null,
    fetchNextPage,
    isLoading: enabled && pages.length === 0 && error === null,
    isFetching:
      refetching !== null || snapshots.some(({ isFetching }) => isFetching),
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
