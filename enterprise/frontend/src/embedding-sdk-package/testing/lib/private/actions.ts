import _ from "underscore";

import type { ExecuteActionResult } from "embedding-sdk-bundle/lib/execute-action";
import type { SdkActionInput } from "embedding-sdk-bundle/types/action";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";

import type { ActionParameters } from "./action-parameters";
import { TEST_PROVIDER_NAME } from "./constants";

export type MetabaseActionMock = {
  definition: SdkActionInput;
  respond: (parameters: ActionParameters) => Promise<ExecuteActionResult>;
};

type ActionHandlers = Pick<MetabaseEmbeddingSdkBundleExports, "executeAction">;

function getActionLabel(input: SdkActionInput) {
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

export function createActionHandlers(
  actions: readonly MetabaseActionMock[],
): ActionHandlers {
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
  };
}
