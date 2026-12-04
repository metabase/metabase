import type {
  CachedHttpActionDefinition,
  RefetchActionQueryOptions,
} from "../use-action-query/types";
import type {
  ActionExecuteError,
  HttpActionParameters,
  HttpActionResult,
} from "../use-action/types";

/**
 * Whether `useActionInfiniteQuery` reads every page by itself, and how many
 * pages at most.
 *
 * @category useActionInfiniteQuery
 */
export type FetchAllPagesOption = boolean | { pageLimit: number };

/**
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryOptions<
  TDefinition extends CachedHttpActionDefinition,
> = {
  /** The first page's parameters. */
  params: HttpActionParameters<TDefinition["parameters"]>;
  /**
   * The next page's parameters, from the last page and every page so far,
   * or `null` (or `undefined`) when there is no next page.
   */
  getNextParams: (
    lastPage: HttpActionResult<TDefinition["result"]>,
    pages: HttpActionResult<TDefinition["result"]>[],
  ) => HttpActionParameters<TDefinition["parameters"]> | null | undefined;
  /**
   * `false` holds every read back, e.g. until the app knows the first page's
   * parameters from another read. Defaults to `true`.
   */
  enabled?: boolean;
  /**
   * Reads each next page as soon as the one before it arrives, until there is
   * no next page, for a list the app shows whole. Reading stops at a page that
   * fails, which it doesn't read again by itself, and once `pages` holds
   * `pageLimit` pages (20 for `true`), with `hasNextPage` still `true`.
   * `fetchNextPage` goes on from there: it reads a failed page again, and
   * reading goes on once that page arrives, while past the limit it reads one
   * page per call. It waits while `refetch` runs; once `refetch` has read the
   * pages it held again, reading goes on past them. When `params` change, it
   * starts again from the first page. A `pageLimit` that isn't a whole number
   * of at least 1 throws. Defaults to `false`.
   */
  fetchAllPages?: FetchAllPagesOption;
};

/**
 * @interface
 * @expand
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryResult<
  TDefinition extends CachedHttpActionDefinition,
> = {
  /** Each page's result, in order, up to the first page that hasn't arrived. */
  pages: HttpActionResult<TDefinition["result"]>[];
  /**
   * `true` when `fetchNextPage` has a page to read: a page that failed after
   * the first page arrived, or the page after `pages`, for which
   * `getNextParams` gives parameters other than those of a page in `pages`.
   * The same parameters give the same page, so a list ends at a page that
   * repeats.
   */
  hasNextPage: boolean;
  /**
   * Reads the next page, or reads a page that failed again, even one that
   * still shows an earlier result. While a page loads, another call joins it.
   * It does nothing without a next page, or while `refetch` reads the pages
   * again.
   */
  fetchNextPage: () => Promise<void>;
  /** `true` while enabled and neither the first page nor an error has arrived. */
  isLoading: boolean;
  /** `true` while a page is read, by this reader or another, or while `refetch` runs. */
  isFetching: boolean;
  /**
   * The error of the first page whose last read failed, or `null`. The pages
   * before it stay in `pages`, and so does its own earlier result, if it had
   * one.
   */
  error: ActionExecuteError | null;
  /**
   * When the request that got the oldest of `pages` was sent to the
   * upstream. The server reuses results, so a later page can be older than
   * one read before it, and an item that moved between pages can show twice,
   * or not at all, until the TTL ends.
   */
  fetchedAt: Date | null;
  /**
   * Reads every page again, in order and without the results kept in this
   * app session, each with the parameters `getNextParams` gives for the page
   * read before it. It stops at a page that fails, that has no next page, or
   * whose next page repeats one it read. The server may still answer with the
   * results it stored, unless `fresh` is set.
   */
  refetch: (options?: RefetchActionQueryOptions) => Promise<void>;
};

/**
 * A data app's `useActionInfiniteQuery`: an HTTP action from the app's schema
 * that declares a cache, the first page's parameters, and how to get the
 * next page's.
 */
export type UseActionInfiniteQuery = <
  TDefinition extends CachedHttpActionDefinition,
>(
  action: TDefinition,
  options: UseActionInfiniteQueryOptions<TDefinition>,
) => UseActionInfiniteQueryResult<TDefinition>;
