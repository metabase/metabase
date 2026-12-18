import _ from "underscore";

import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";
import type {
  HttpActionPagesSnapshot,
  HttpActionPagesTarget,
  HttpActionReadSnapshot,
  HttpActionReadTarget,
  QueryHttpActionResult,
} from "embedding-sdk-bundle/lib/query-http-action";
import type { SdkActionInput } from "embedding-sdk-bundle/types/action";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { stableStringifyQuery } from "embedding-sdk-package/hooks/public/use-metabase-query/stable-query-key";

import type { ActionParameters } from "./action-parameters";
import { TEST_PROVIDER_NAME } from "./constants";
import { notifyMockSdkStore } from "./install";

export type MetabaseActionMock = {
  definition: SdkActionInput;
  respond: (parameters: ActionParameters) => Promise<ExecuteActionResult>;
  /** `false` for an HTTP action the viewer can't run in the app. Defaults to `true`. */
  canExecute?: boolean;
};

/** The entity ids of the mocked HTTP actions that the viewer can run, as the app's bundle lists them. */
export function getRunnableActionIds(
  actions: readonly MetabaseActionMock[],
): string[] {
  return actions.flatMap(({ definition, canExecute = true }) =>
    canExecute && typeof definition === "object" && "type" in definition
      ? [definition.entityId]
      : [],
  );
}

type ActionHandlers = Pick<
  MetabaseEmbeddingSdkBundleExports,
  | "executeAction"
  | "queryHttpAction"
  | "getHttpActionReadSelector"
  | "queryHttpActionPages"
  | "getHttpActionPagesSelector"
>;

type PagesData = NonNullable<HttpActionPagesSnapshot["data"]>;

const NO_READ: HttpActionReadSnapshot<never> = {
  data: null,
  error: undefined,
  isFetching: false,
};

const NO_PAGES: PagesData = { pages: [], pageParams: [] };

/** The TTL of the fake's reads: it keeps each one until a refetch, as the bundle keeps a result until its TTL passes. */
const READ_TTL_SECONDS = 3600;

export function getActionLabel(input: SdkActionInput) {
  if (typeof input !== "object") {
    return String(input);
  }

  return String("entityId" in input ? input.entityId : input.action.id);
}

function createNoActionMockError(input: SdkActionInput) {
  return new Error(
    `No mock for action "${getActionLabel(input)}". Pass mockDataAppAction for it in ${TEST_PROVIDER_NAME} dataAppActions.`,
  );
}

const getReadKey = ({ definition, parameters }: HttpActionReadTarget) =>
  stableStringifyQuery([definition.entityId, parameters]);

/**
 * What may answer a read instead of a call, as the bundle's cache answers it:
 * the data its last read got, unless that read failed, or the read in flight
 * (`"memory"`), only the read in flight (`"join"`), or nothing (`"none"`).
 */
type ReadReuse = "memory" | "join" | "none";

/** The reads of one kind, kept here as the mock store holds no state. */
function createReads<TData>() {
  const snapshots = new Map<string, HttpActionReadSnapshot<TData>>();
  const runningReads = new Map<string, Promise<TData>>();

  function setRead(key: string, read: HttpActionReadSnapshot<TData>) {
    snapshots.set(key, read);
    notifyMockSdkStore();
  }

  function getRead(key: string) {
    return snapshots.get(key) ?? NO_READ;
  }

  return {
    getRead,
    select: (key: string) => () => getRead(key),
    read: (
      key: string,
      read: (data: TData | null) => Promise<TData>,
      reuse: ReadReuse,
    ): Promise<TData> => {
      const { data, error } = getRead(key);
      const runningRead = runningReads.get(key);
      if (reuse !== "none" && runningRead !== undefined) {
        return runningRead;
      }
      if (reuse === "memory" && data !== null && error === undefined) {
        return Promise.resolve(data);
      }

      setRead(key, { data, error: undefined, isFetching: true });
      const promise = read(data).then(
        (next) => {
          setRead(key, { data: next, error: undefined, isFetching: false });
          return next;
        },
        (nextError: unknown) => {
          setRead(key, { data, error: nextError, isFetching: false });
          throw nextError;
        },
      );
      const forget = () => {
        if (runningReads.get(key) === promise) {
          runningReads.delete(key);
        }
      };
      runningReads.set(key, promise);
      promise.then(forget, forget);
      return promise;
    },
  };
}

function toReadResult(read: Promise<unknown>): QueryHttpActionResult {
  return {
    promise: read.then(
      () => undefined,
      () => undefined,
    ),
    release: () => undefined,
  };
}

export function createActionHandlers(
  actions: readonly MetabaseActionMock[],
): ActionHandlers {
  const reads = createReads<NonNullable<HttpActionReadSnapshot["data"]>>();
  const lists = createReads<PagesData>();

  async function respond(
    input: SdkActionInput,
    parameters: ActionParameters,
  ): Promise<ExecuteActionResult> {
    const mock = actions.find(({ definition }) => _.isEqual(definition, input));

    if (!mock) {
      throw createNoActionMockError(input);
    }

    return mock.respond(parameters);
  }

  /** A page of the action, which every reader of its parameters shares, a list's included. */
  function readPage(target: HttpActionReadTarget, reuse: ReadReuse) {
    return reads.read(
      getReadKey(target),
      async () => {
        const result = await respond(target.definition, target.parameters);
        return { result, fetchedAt: Date.now(), ttlSeconds: READ_TTL_SECONDS };
      },
      reuse,
    );
  }

  /** The next page with `readsNext`, else every page the list held again, as the bundle reads them. */
  async function readPages(
    { getNextParams, ...target }: HttpActionPagesTarget,
    data: PagesData | null,
    readsNext: boolean,
    isRefetch: boolean,
  ) {
    const isNext = readsNext && data !== null;
    let list = isNext ? data : NO_PAGES;
    const count = isNext ? 1 : Math.max(data?.pages.length ?? 0, 1);

    for (let index = 0; index < count; index++) {
      const lastPage = list.pages.at(-1);
      const parameters =
        lastPage === undefined
          ? target.parameters
          : getNextParams(
              lastPage.result,
              list.pages.map(({ result }) => result),
              list.pageParams,
            );
      if (parameters === null || parameters === undefined) {
        break;
      }
      const page = await readPage(
        { ...target, parameters },
        isRefetch ? "none" : "memory",
      );
      list = {
        pages: [...list.pages, page],
        pageParams: [...list.pageParams, parameters],
      };
    }
    return list;
  }

  const getListKey = (target: HttpActionPagesTarget) =>
    `${target.listId}${getReadKey(target)}`;
  // The lists whose last read failed at their next page, as RTK's `isFetchNextPageError` tells.
  const listsFailedAtNextPage = new Set<string>();

  return {
    executeAction:
      () =>
      ({ actionId, parameters = {} }) =>
        respond(actionId, parameters),
    queryHttpAction: () => (target) =>
      toReadResult(
        readPage(target, target.refetch === true ? "none" : "memory"),
      ),
    getHttpActionReadSelector: (target) => reads.select(getReadKey(target)),
    queryHttpActionPages:
      () =>
      ({ direction, refetch, ...target }) => {
        const key = getListKey(target);
        // A failed read of the whole list keeps the pages it had, so the page
        // that failed is its next page, which only reading the list again reaches.
        const readsNext =
          direction === "forward" &&
          (lists.getRead(key).error === undefined ||
            listsFailedAtNextPage.has(key));
        const isRefetch = refetch === true;
        const reuse = isRefetch ? "none" : readsNext ? "join" : "memory";
        const read = lists.read(
          key,
          (data) => {
            listsFailedAtNextPage.delete(key);
            return readPages(target, data, readsNext, isRefetch).catch(
              (error: unknown) => {
                if (readsNext) {
                  listsFailedAtNextPage.add(key);
                }
                throw error;
              },
            );
          },
          reuse,
        );
        return toReadResult(read);
      },
    getHttpActionPagesSelector: (target) => lists.select(getListKey(target)),
  };
}
