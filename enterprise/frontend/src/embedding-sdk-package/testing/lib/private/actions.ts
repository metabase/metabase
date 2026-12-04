import _ from "underscore";

import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";
import type {
  HttpActionReadSnapshot,
  HttpActionReadTarget,
} from "embedding-sdk-bundle/lib/query-http-action";
import type { SdkActionInput } from "embedding-sdk-bundle/types/action";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { stableStringifyQuery } from "embedding-sdk-package/hooks/public/use-metabase-query/stable-query-key";

import type { ActionParameters } from "./action-parameters";
import { TEST_PROVIDER_NAME } from "./constants";

export type MetabaseActionMock = {
  definition: SdkActionInput;
  respond: (parameters: ActionParameters) => Promise<ExecuteActionResult>;
};

type ActionHandlers = Pick<
  MetabaseEmbeddingSdkBundleExports,
  "executeAction" | "queryHttpAction" | "watchHttpAction"
>;

const NO_READ: HttpActionReadSnapshot = {
  data: null,
  error: undefined,
  isFetching: false,
};

function getActionLabel(input: SdkActionInput) {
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

const getReadKey = ({ definition, parameters = {} }: HttpActionReadTarget) =>
  stableStringifyQuery([definition.entityId, parameters]);

export function createActionHandlers(
  actions: readonly MetabaseActionMock[],
): ActionHandlers {
  // The mock bundle's store doesn't notify, so the reads are kept here.
  const reads = new Map<string, HttpActionReadSnapshot>();
  const listeners = new Set<() => void>();

  function setRead(key: string, read: HttpActionReadSnapshot) {
    reads.set(key, read);
    listeners.forEach((listener) => listener());
  }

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

  return {
    executeAction:
      () =>
      ({ actionId, parameters = {} }) =>
        respond(actionId, parameters),
    queryHttpAction:
      () =>
      ({ definition, parameters = {} }) => {
        const key = getReadKey({ definition, parameters });
        const { data } = reads.get(key) ?? NO_READ;
        setRead(key, { data, error: undefined, isFetching: true });

        return {
          promise: respond(definition, parameters).then(
            (result) =>
              setRead(key, {
                data: { result, fetchedAt: Date.now() },
                error: undefined,
                isFetching: false,
              }),
            (error: unknown) =>
              setRead(key, { data, error, isFetching: false }),
          ),
          release: () => undefined,
        };
      },
    watchHttpAction: () => (target) => {
      const key = getReadKey(target);

      return {
        subscribe: (onChange) => {
          listeners.add(onChange);
          return () => {
            listeners.delete(onChange);
          };
        },
        getSnapshot: () => reads.get(key) ?? NO_READ,
      };
    },
  };
}
