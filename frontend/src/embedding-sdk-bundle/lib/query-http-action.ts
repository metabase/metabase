import { createSelector } from "@reduxjs/toolkit";
import { type InfiniteData, QueryStatus } from "@reduxjs/toolkit/query";

import type { SdkStore, SdkStoreState } from "embedding-sdk-bundle/store/types";
import type { SdkHttpActionDefinition } from "embedding-sdk-bundle/types/action";
import {
  actionApi,
  isUnexpiredRead,
  queryHttpAction as queryHttpActionEndpoint,
  queryHttpActionPages as queryHttpActionPagesEndpoint,
} from "metabase/api/action";
import type {
  BaseEntityId,
  HttpActionRead,
  HttpActionTestParameters,
  QueryHttpActionPagesRequest,
  QueryHttpActionRequest,
} from "metabase-types/api";

import type { ExecuteActionResult } from "./execute-action";

export type HttpActionReadTarget = {
  /** An entry of the app's schema that declares a cache. */
  definition: SdkHttpActionDefinition & { cache: { ttlSeconds: number } };
  parameters: Record<string, unknown>;
};

/** A reader's list of an HTTP action that caches, from the first page's parameters. */
export type HttpActionPagesTarget = HttpActionReadTarget & {
  /** Keeps each reader's list apart, as two lists of the same first page may read on differently. */
  listId: string;
  /** The next page's parameters, or `null` (or `undefined`) for none. */
  getNextParams: (
    lastPage: ExecuteActionResult,
    pages: ExecuteActionResult[],
    pageParams: Record<string, unknown>[],
  ) => Record<string, unknown> | null | undefined;
};

type ReadOptions = {
  /** Asks the server for a new result, which it honors for a superuser only. */
  fresh?: boolean;
  /** Skips the results kept in memory, but not the server's. */
  skipMemory?: boolean;
};

export type QueryHttpActionParams = HttpActionReadTarget & ReadOptions;

export type QueryHttpActionPagesParams = HttpActionPagesTarget &
  ReadOptions & {
    /** `"forward"` reads the page after the list's last one. */
    direction?: "forward";
  };

export type QueryHttpActionResult = {
  /** Settles when the read does, and never rejects: its outcome is in the read's selector's snapshot. */
  promise: Promise<void>;
  /** Lets the result go: unused, it is dropped after five minutes. */
  release: () => void;
};

export type HttpActionReadSnapshot<TData = HttpActionRead> = {
  /** The last result, whose `fetchedAt` is when its upstream answered, in ms on this browser's clock. */
  data: TData | null;
  /** The last read's error, or `undefined` after a success or while a read runs. */
  error: unknown;
  isFetching: boolean;
};

export type HttpActionPagesSnapshot = HttpActionReadSnapshot<
  InfiniteData<HttpActionRead, Record<string, unknown>>
>;

const getQueryArgs = ({
  definition,
  parameters,
}: HttpActionReadTarget): QueryHttpActionRequest => ({
  // The schema generator writes the entity id the server gave the action. The
  // server checks the id: one it doesn't take answers 400, the read's error.
  id: definition.entityId as BaseEntityId,
  // Forwarded unchanged: the SDK keeps the parameter bag loose, and the
  // endpoint validates the values server-side.
  parameters: parameters as HttpActionTestParameters,
  maxTtlSeconds: definition.cache.ttlSeconds,
});

const getPagesArgs = ({
  listId,
  getNextParams,
  ...target
}: HttpActionPagesTarget): QueryHttpActionPagesRequest => ({
  ...getQueryArgs(target),
  listId,
  // Loose for the same reason as the parameters.
  getNextParams: getNextParams as QueryHttpActionPagesRequest["getNextParams"],
});

/**
 * Dispatches `initiate` once `wait` settles, unless the read is released
 * first, and holds what it starts until `release`.
 */
function startRead(
  wait: Promise<unknown> | undefined,
  initiate: () => PromiseLike<unknown> & { unsubscribe: () => void },
): QueryHttpActionResult {
  let subscription: { unsubscribe: () => void } | undefined;
  let isReleased = false;

  const start = async () => {
    if (!isReleased) {
      const started = initiate();
      subscription = started;
      await started;
    }
  };

  return {
    // Without a wait, the read starts now, so that a call right after joins it.
    promise: wait === undefined ? start() : wait.then(start),
    release: () => {
      isReleased = true;
      subscription?.unsubscribe();
    },
  };
}

/**
 * Starts a read of an HTTP action that caches, through the store's RTK Query
 * cache: identical reads join the one in flight, and a result is served again
 * until the smaller of the server's and the schema's TTL passes. The read's
 * subscription keeps the result until `release`.
 */
export const queryHttpAction =
  (reduxStore: SdkStore) =>
  ({
    fresh,
    skipMemory,
    ...target
  }: QueryHttpActionParams): QueryHttpActionResult => {
    const args = { ...getQueryArgs(target), fresh };

    return startRead(
      // A read in flight would answer this one, without `fresh`.
      fresh === true
        ? reduxStore.dispatch(
            actionApi.util.getRunningQueryThunk("queryHttpAction", args),
          )
        : undefined,
      () =>
        reduxStore.dispatch(
          queryHttpActionEndpoint.initiate(args, {
            forceRefetch: fresh === true || skipMemory === true,
          }),
        ),
    );
  };

/**
 * Starts a read of a reader's list of an HTTP action that caches, one entry
 * for the list: its first page, the next page with `direction`, or every page
 * again with `fresh` or `skipMemory`. Each page is a read like
 * `queryHttpAction`'s, so a page another reader holds comes from memory. A
 * list whose last read failed, or one of whose pages expired, is read again,
 * and so is a list whose refetch failed, when its next page is read.
 */
export const queryHttpActionPages =
  (reduxStore: SdkStore) =>
  ({
    direction,
    fresh,
    skipMemory,
    ...target
  }: QueryHttpActionPagesParams): QueryHttpActionResult => {
    const args = { ...getPagesArgs(target), fresh, skipMemory };
    const isRefetch = fresh === true || skipMemory === true;
    const getReadOptions = () => {
      const { data, isError, isFetchNextPageError } =
        queryHttpActionPagesEndpoint.select(args)(reduxStore.getState());
      // A failed refetch keeps the list it had, so the page that failed is
      // the next page, which only reading the list again reaches.
      const readDirection =
        isError && !isFetchNextPageError ? undefined : direction;
      // RTK never checks an infinite entry's own `forceRefetch`.
      const isStale =
        isError ||
        (data?.pages.some((page) => !isUnexpiredRead(page)) ?? false);
      return {
        direction: readDirection,
        forceRefetch: isRefetch || (readDirection === undefined && isStale),
      };
    };

    return startRead(
      // A read in flight would answer a refetch with the pages it replaces.
      isRefetch
        ? reduxStore.dispatch(
            actionApi.util.getRunningQueryThunk("queryHttpActionPages", args),
          )
        : undefined,
      () =>
        reduxStore.dispatch(
          queryHttpActionPagesEndpoint.initiate(args, {
            ...getReadOptions(),
            initialPageParam: args.parameters,
          }),
        ),
    );
  };

const toSnapshot = <TData>({
  data,
  error,
  status,
}: {
  data?: TData;
  error?: unknown;
  status: QueryStatus;
}): HttpActionReadSnapshot<TData> => ({
  data: data ?? null,
  error: status === QueryStatus.rejected ? error : undefined,
  isFetching: status === QueryStatus.pending,
});

/**
 * Selects what the store keeps for a read of an HTTP action that caches, so
 * that every reader of the same action and parameters shows the same result.
 * The selector returns the same object until the entry changes.
 */
export const getHttpActionReadSelector = (
  target: HttpActionReadTarget,
): ((state: SdkStoreState) => HttpActionReadSnapshot) =>
  createSelector(
    queryHttpActionEndpoint.select(getQueryArgs(target)),
    toSnapshot<HttpActionRead>,
  );

/** Selects what the store keeps for a reader's list, as `getHttpActionReadSelector` does for a read. */
export const getHttpActionPagesSelector = (
  target: HttpActionPagesTarget,
): ((state: SdkStoreState) => HttpActionPagesSnapshot) =>
  createSelector(
    queryHttpActionPagesEndpoint.select(getPagesArgs(target)),
    toSnapshot<InfiniteData<HttpActionRead, Record<string, unknown>>>,
  );
