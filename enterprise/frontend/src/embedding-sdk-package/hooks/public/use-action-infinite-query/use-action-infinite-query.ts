import { useCallback, useEffect, useId, useMemo } from "react";
import { useLatest } from "react-use";

import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";

import type {
  CachedHttpActionDefinition,
  RefetchActionQueryOptions,
} from "../use-action-query/types";
import {
  checkCached,
  useHttpActionRead,
} from "../use-action-query/use-action-query";
import type { HttpActionResult } from "../use-action/types";
import { getEmbeddingSdkBundle } from "../use-metabase-query/bundle";
import { stableStringifyQuery } from "../use-metabase-query/stable-query-key";

import type {
  FetchAllPagesOption,
  UseActionInfiniteQuery,
  UseActionInfiniteQueryOptions,
  UseActionInfiniteQueryResult,
} from "./types";

// A third of the per-user upstream budget of 60 calls a minute, so that an app
// with two such lists stays within it on a cold cache.
const DEFAULT_PAGE_LIMIT = 20;

/** How many pages `fetchAllPages` reads by itself, or `null` when it is off. */
function getPageLimit(
  fetchAllPages: FetchAllPagesOption = false,
): number | null {
  if (fetchAllPages === false) {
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
  nextParams: TParams | null | undefined,
  pageParams: readonly object[],
): TParams | null {
  if (nextParams === null || nextParams === undefined) {
    return null;
  }
  const key = stableStringifyQuery(nextParams);
  return pageParams.some((params) => stableStringifyQuery(params) === key)
    ? null
    : nextParams;
}

/**
 * Reads an HTTP action that caches page after page: the first page on mount
 * and whenever `params` change, and each next page on `fetchNextPage`, with
 * the parameters `getNextParams` gives. Each page is read like a
 * `useActionQuery` read of the same parameters, so a page that one of them
 * holds comes from memory.
 *
 * @function
 * @category useActionInfiniteQuery
 */
const useActionInfiniteQueryImpl = <
  TDefinition extends CachedHttpActionDefinition,
>(
  definition: TDefinition,
  {
    params,
    getNextParams,
    enabled = true,
    fetchAllPages,
  }: UseActionInfiniteQueryOptions<TDefinition>,
): UseActionInfiniteQueryResult<TDefinition> => {
  type Page = HttpActionResult<TDefinition["result"]>;

  checkCached(definition, "useActionInfiniteQuery");
  const pageLimit = getPageLimit(fetchAllPages);
  // Each reader keeps its own list, so that lists with other getNextParams don't mix.
  const listId = useId();
  const latestGetNextParams = useLatest(getNextParams);
  // The list reads on with the getNextParams of the last render, which an app usually passes inline.
  const readNextParams = useCallback(
    (
      lastPage: ExecuteActionResult,
      pages: ExecuteActionResult[],
      pageParams: readonly object[],
    ) =>
      getUnlistedParams(
        // The schema entry describes the action's result; the server checks the action.
        latestGetNextParams.current(lastPage as Page, pages as Page[]),
        pageParams,
      ),
    [latestGetNextParams],
  );
  const bundle = getEmbeddingSdkBundle();
  const { data, error, isFetching, run } = useHttpActionRead(
    "useActionInfiniteQuery",
    bundle?.queryHttpActionPages,
    bundle?.getHttpActionPagesSelector,
    { listId, definition, parameters: params, getNextParams: readNextParams },
    enabled,
  );

  const reads = data?.pages;
  const pages = useMemo(
    // The schema entry describes the action's result; the server checks the action.
    () => (reads ?? []).map(({ result }) => result as Page),
    [reads],
  );
  const lastPage = pages.at(-1);
  // After a read that failed, `fetchNextPage` reads the page that failed again.
  const hasNextPage =
    lastPage !== undefined &&
    (error !== null ||
      readNextParams(lastPage, pages, data?.pageParams ?? []) !== null);

  const latest = useLatest({ hasNextPage });
  const fetchNextPage = useCallback(async () => {
    if (latest.current.hasNextPage) {
      await run({ direction: "forward" });
    }
  }, [latest, run]);
  const refetch = useCallback(
    ({ fresh }: RefetchActionQueryOptions = {}) =>
      run({ fresh, skipMemory: true }),
    [run],
  );

  const canReadNextPageByItself =
    pageLimit !== null &&
    pages.length < pageLimit &&
    enabled &&
    hasNextPage &&
    !isFetching &&
    error === null;
  // `pages.length` too, as `fetchNextPage` stays the same function: a page
  // that memory holds may arrive without a render that shows it loading.
  useEffect(() => {
    if (canReadNextPageByItself) {
      fetchNextPage();
    }
  }, [canReadNextPageByItself, fetchNextPage, pages.length]);

  const fetchedAt = useMemo(
    () =>
      reads === undefined
        ? null
        : new Date(Math.min(...reads.map(({ fetchedAt }) => fetchedAt))),
    [reads],
  );

  return {
    pages,
    hasNextPage,
    fetchNextPage,
    isLoading: enabled && pages.length === 0 && error === null,
    isFetching,
    error,
    fetchedAt,
    refetch,
  };
};

/** @notExported UseActionInfiniteQuery */
export const useActionInfiniteQuery: UseActionInfiniteQuery =
  useActionInfiniteQueryImpl;
