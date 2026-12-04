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
};

/**
 * @interface
 * @expand
 * @category useActionInfiniteQuery
 */
export type UseActionInfiniteQueryResult<
  TDefinition extends CachedHttpActionDefinition,
> = {
  /** Each page's result, in order. */
  pages: HttpActionResult<TDefinition["result"]>[];
  /** `true` when `getNextParams` gives parameters for a page after `pages`. */
  hasNextPage: boolean;
  /**
   * Reads the next page. While it loads, another call joins it, and after it
   * failed, a call reads it again. It does nothing without a next page, or
   * while `refetch` reads the pages again.
   */
  fetchNextPage: () => Promise<void>;
  /** `true` while enabled and neither the first page nor an error has arrived. */
  isLoading: boolean;
  /** `true` while the list reads a page, or while `refetch` runs. */
  isFetching: boolean;
  /**
   * The error of the list's last read, or `null` once a read succeeds.
   * `pages` keeps what it held before that read.
   */
  error: ActionExecuteError | null;
  /**
   * When the upstream answered with the oldest of `pages`. The server reuses
   * results, so a later page can be older than one read before it, and an
   * item that moved between pages can show twice, or not at all, until the
   * TTL ends.
   */
  fetchedAt: Date | null;
  /**
   * Reads every page again, in order and without the results kept in this
   * app session, each with the parameters `getNextParams` gives for the page
   * read before it, until a page has no next page. When a page fails, the list
   * keeps the pages it had before, with the error. The server may still answer
   * with the results it stored, unless `fresh` is set.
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
