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
};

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

export function getActionLabel(input: SdkActionInput) {
  if (typeof input !== "object") {
    return String(input);
  }

  if ("type" in input) {
    return input.entity_id;
  }

  return String("entityId" in input ? input.entityId : input.action.id);
}

function createNoActionMockError(input: SdkActionInput) {
  return new Error(
    `No mock for action "${getActionLabel(input)}". Pass mockDataAppAction for it in ${TEST_PROVIDER_NAME} dataAppActions.`,
  );
}

const getReadKey = ({ definition, parameters }: HttpActionReadTarget) =>
  stableStringifyQuery([definition.entity_id, parameters]);

/** The reads of one kind, kept here as the mock store holds no state. */
function createReads<TData>() {
  const snapshots = new Map<string, HttpActionReadSnapshot<TData>>();

  function setRead(key: string, read: HttpActionReadSnapshot<TData>) {
    snapshots.set(key, read);
    notifyMockSdkStore();
  }

  return {
    select: (key: string) => () => snapshots.get(key) ?? NO_READ,
    start: (
      key: string,
      read: (data: TData | null) => Promise<TData>,
    ): QueryHttpActionResult => {
      const { data } = snapshots.get(key) ?? NO_READ;
      setRead(key, { data, error: undefined, isFetching: true });

      return {
        promise: read(data).then(
          (next) =>
            setRead(key, { data: next, error: undefined, isFetching: false }),
          (error: unknown) => setRead(key, { data, error, isFetching: false }),
        ),
        release: () => undefined,
      };
    },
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

  async function readPage({ definition, parameters }: HttpActionReadTarget) {
    const result = await respond(definition, parameters);
    return { result, fetchedAt: Date.now(), ttlSeconds: 0 };
  }

  /** The next page with `direction`, else every page the list held again, as the bundle reads them. */
  async function readPages(
    { getNextParams, ...target }: HttpActionPagesTarget,
    data: PagesData | null,
    direction: "forward" | undefined,
  ) {
    const isNext = direction === "forward" && data !== null;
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
      const page = await readPage({ ...target, parameters });
      list = {
        pages: [...list.pages, page],
        pageParams: [...list.pageParams, parameters],
      };
    }
    return list;
  }

  const getListKey = (target: HttpActionPagesTarget) =>
    `${target.listId}${getReadKey(target)}`;

  return {
    executeAction:
      () =>
      ({ actionId, parameters = {} }) =>
        respond(actionId, parameters),
    queryHttpAction: () => (target) =>
      reads.start(getReadKey(target), () => readPage(target)),
    getHttpActionReadSelector: (target) => reads.select(getReadKey(target)),
    queryHttpActionPages:
      () =>
      ({ direction, ...target }) =>
        lists.start(getListKey(target), (data) =>
          readPages(target, data, direction),
        ),
    getHttpActionPagesSelector: (target) => lists.select(getListKey(target)),
  };
}
