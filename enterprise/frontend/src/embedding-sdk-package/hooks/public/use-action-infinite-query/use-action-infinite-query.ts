import { useCallback, useEffect, useId, useMemo } from "react";
import { useLatest } from "react-use";

import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";

import { useHttpActionRead } from "../use-action-query/use-action-query";
import type { DefinedHttpAction, HttpActionResult } from "../use-action/types";
import { getEmbeddingSdkBundle } from "../use-metabase-query/bundle";
import { stableStringifyQuery } from "../use-metabase-query/stable-query-key";

import type {
  UseActionInfiniteQuery,
  UseActionInfiniteQueryOptions,
  UseActionInfiniteQueryResult,
} from "./types";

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
 * Reads an HTTP action whose service keeps a cache of its results page after
 * page: the first page on mount and whenever `params` change, and each next
 * page on `fetchNextPage`, with the parameters `getNextParams` gives. Each
 * page is read like a `useActionQuery` read of the same parameters, so a page
 * that one of them holds comes from memory.
 *
 * @function
 * @category useActionInfiniteQuery
 */
const useActionInfiniteQueryImpl = <TDefinition extends DefinedHttpAction>(
  definition: TDefinition,
  {
    params,
    getNextParams,
    enabled = true,
    maxPages,
  }: UseActionInfiniteQueryOptions<TDefinition>,
): UseActionInfiniteQueryResult<TDefinition> => {
  type Page = HttpActionResult<TDefinition>;

  if (maxPages !== undefined && (!Number.isInteger(maxPages) || maxPages < 1)) {
    throw new Error(
      "useActionInfiniteQuery: maxPages must be a whole number of at least 1.",
    );
  }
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
        // The definition describes the action's result; the server checks the action.
        latestGetNextParams.current(lastPage as Page, pages as Page[]),
        pageParams,
      ),
    [latestGetNextParams],
  );
  const bundle = getEmbeddingSdkBundle();
  const { data, error, isLoading, isFetching, canExecute, run, refetch } =
    useHttpActionRead(
      "useActionInfiniteQuery",
      bundle?.queryHttpActionPages,
      bundle?.getHttpActionPagesSelector,
      { listId, definition, parameters: params, getNextParams: readNextParams },
      enabled,
    );

  const reads = data?.pages;
  const pages = useMemo(
    // The definition describes the action's result; the server checks the action.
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

  const canReadNextPageByItself =
    maxPages !== undefined &&
    pages.length < maxPages &&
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
    isLoading,
    // the effect reads the next page after the render that shows the one before it
    isFetching: isFetching || canReadNextPageByItself,
    error,
    fetchedAt,
    refetch,
    canExecute,
  };
};

/** @notExported UseActionInfiniteQuery */
export const useActionInfiniteQuery: UseActionInfiniteQuery =
  useActionInfiniteQueryImpl;
