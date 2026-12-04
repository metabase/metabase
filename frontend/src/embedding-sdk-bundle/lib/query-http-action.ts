import { createSelector } from "@reduxjs/toolkit";
import { QueryStatus } from "@reduxjs/toolkit/query";

import type { SdkStore } from "embedding-sdk-bundle/store/types";
import type { SdkHttpActionDefinition } from "embedding-sdk-bundle/types/action";
import {
  actionApi,
  queryHttpAction as queryHttpActionEndpoint,
} from "metabase/api/action";
import type {
  ParametersForActionExecution,
  QueryHttpActionRequest,
} from "metabase-types/api";
import { isBaseEntityID } from "metabase-types/api";

import type { ExecuteActionResult } from "./execute-action";

export type HttpActionReadTarget = {
  /** An entry of the app's schema that declares a cache. */
  definition: SdkHttpActionDefinition & { cache: { ttlSeconds: number } };
  parameters?: Record<string, unknown>;
};

export type QueryHttpActionParams = HttpActionReadTarget & {
  /** Asks the server for a new result, which it honors for a superuser only. */
  fresh?: boolean;
  /** Skips the result kept in memory, but not the server's. */
  skipMemory?: boolean;
};

export type QueryHttpActionResult = {
  /** Settles when the read does, and never rejects: its outcome is in `watchHttpAction`'s snapshot. */
  promise: Promise<void>;
  /** Lets the result go: unused, it is dropped after five minutes. */
  release: () => void;
};

export type HttpActionReadSnapshot = {
  /** The last result read, and when its upstream answered, in ms on this browser's clock. */
  data: { result: ExecuteActionResult; fetchedAt: number } | null;
  /** The error of the last read, or `undefined` after a success or while a read runs. */
  error: unknown;
  isFetching: boolean;
};

export type HttpActionReadWatch = {
  subscribe: (onChange: () => void) => () => void;
  getSnapshot: () => HttpActionReadSnapshot;
};

function getQueryArgs({
  definition,
  parameters = {},
}: HttpActionReadTarget): QueryHttpActionRequest | Error {
  const { entityId } = definition;

  if (!isBaseEntityID(entityId)) {
    return new Error(`Invalid action id: ${entityId}`);
  }

  return {
    id: entityId,
    // Forwarded unchanged: the SDK keeps the parameter bag loose, and the
    // endpoint validates the values server-side.
    parameters: parameters as ParametersForActionExecution,
    maxTtlSeconds: definition.cache.ttlSeconds,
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
    const args = getQueryArgs(target);

    if (args instanceof Error) {
      return { promise: Promise.resolve(), release: () => undefined };
    }

    let subscription: { unsubscribe: () => void } | undefined;
    let isReleased = false;

    const read = async () => {
      if (fresh === true) {
        // A read in flight would answer this one, without `fresh`.
        await reduxStore.dispatch(
          actionApi.util.getRunningQueryThunk("queryHttpAction", args),
        );
      }

      if (!isReleased) {
        const started = reduxStore.dispatch(
          queryHttpActionEndpoint.initiate({ ...args, fresh, skipMemory }),
        );
        subscription = started;
        await started;
      }
    };

    return {
      promise: read(),
      release: () => {
        isReleased = true;
        subscription?.unsubscribe();
      },
    };
  };

/**
 * Watches what the store keeps for a read of an HTTP action that caches, so
 * that every reader of the same action and parameters shows the same result.
 * `getSnapshot` returns the same object until the entry changes.
 */
export const watchHttpAction =
  (reduxStore: SdkStore) =>
  (target: HttpActionReadTarget): HttpActionReadWatch => {
    const args = getQueryArgs(target);

    if (args instanceof Error) {
      const snapshot = { data: null, error: args, isFetching: false };
      return { subscribe: () => () => undefined, getSnapshot: () => snapshot };
    }

    const selectSnapshot = createSelector(
      queryHttpActionEndpoint.select(args),
      ({ data, error, status }): HttpActionReadSnapshot => ({
        data:
          data === undefined
            ? null
            : { result: data.result, fetchedAt: data.fetchedAt },
        error: status === QueryStatus.rejected ? error : undefined,
        isFetching: status === QueryStatus.pending,
      }),
    );

    return {
      subscribe: (onChange) => reduxStore.subscribe(onChange),
      getSnapshot: () => selectSnapshot(reduxStore.getState()),
    };
  };
