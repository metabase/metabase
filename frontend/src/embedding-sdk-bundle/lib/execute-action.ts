import {
  type DevAction,
  fetchDevAction,
  fetchDevHttpAction,
} from "embedding-sdk-bundle/lib/fetch-dev-resource";
import { translateEntityId } from "embedding-sdk-bundle/lib/translate-entity-id";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import type {
  SdkActionDefinition,
  SdkActionId,
  SdkActionInput,
  SdkHttpActionDefinition,
  SdkLegacyActionDefinition,
} from "embedding-sdk-bundle/types/action";
import {
  executeAction as executeActionMutation,
  executeUnsavedAction as executeUnsavedActionMutation,
  runHttpActionDefinition as runHttpActionDefinitionMutation,
} from "metabase/api/action";
import { getUserIsAdmin, loadCurrentUser } from "metabase/current-user";
import { isDataApp, isDataAppDev } from "metabase/embedding-sdk/config";
import type {
  BaseEntityId,
  HttpActionPreview,
  HttpActionTestParameters,
  ParametersForActionExecution,
  WritebackActionId,
} from "metabase-types/api";
import { isBaseEntityID } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

type ActionParametersPayload = Record<string, unknown>;

export type ExecuteActionParams = {
  actionId: SdkActionInput;
  parameters?: ActionParametersPayload;
  /** The submission's id, which only an HTTP action sends. */
  requestId?: string;
};

/**
 * Loose response shape from the execute-action endpoint. The body varies
 * by action kind (created-row / rows-updated / rows-deleted / rows-affected
 * success+counts, or an HTTP action's result fields). The package hook types
 * it from the action's definition; this lib stays loose.
 */
export type ExecuteActionResult = Record<string, unknown>;

/**
 * Narrows the SDK's loose `SdkActionId` (which keeps entity ids as a plain
 * string for ergonomics) into the id the endpoint accepts: a numeric action id
 * or a branded `entity_id`. Throws on a string that is neither.
 */
const parseActionId = (
  actionId: SdkActionId,
): WritebackActionId | BaseEntityId => {
  if (typeof actionId === "number" || isBaseEntityID(actionId)) {
    return actionId;
  }

  throw new Error(`Invalid action id: ${actionId}`);
};

const isHttpActionDefinition = (
  input: SdkActionInput,
): input is SdkHttpActionDefinition =>
  isObject(input) && "type" in input && input.type === "http_action";

const isActionDefinition = (
  input: SdkActionInput,
): input is SdkActionDefinition => isObject(input) && "entityId" in input;

const isLegacyActionDefinition = (
  input: SdkActionInput,
): input is SdkLegacyActionDefinition =>
  isObject(input) && "action" in input && isObject(input.action);

function toRawActionId(input: SdkActionId): SdkActionId {
  if (isDataApp()) {
    throw new Error(
      `Action ${input} was passed to \`useAction\` as a raw id. A data app must pass a \`defineAction(...)\` definition.`,
    );
  }

  return input;
}

async function resolveDevAction(
  reduxStore: SdkStore,
  { entityId, kind, table }: SdkActionDefinition,
): Promise<DevAction> {
  return table === undefined
    ? fetchDevAction(reduxStore, entityId)
    : { kind, table_id: table.id };
}

async function executeDefinedAction(
  reduxStore: SdkStore,
  definition: SdkActionDefinition,
  parameters: ActionParametersPayload,
): Promise<ExecuteActionResult> {
  if (isDataAppDev()) {
    const { kind, table_id, visualization_settings } = await resolveDevAction(
      reduxStore,
      definition,
    );

    return reduxStore
      .dispatch(
        executeUnsavedActionMutation.initiate({
          // The form settings hide fields and give defaults, which the
          // published app's saved action applies too.
          action: {
            name: kind,
            type: "implicit",
            kind,
            table_id,
            visualization_settings,
          },
          // Forwarded unchanged: the SDK keeps the parameter bag loose, and the
          // endpoint validates the values server-side.
          parameters: parameters as ParametersForActionExecution,
        }),
      )
      .unwrap();
  }

  return executeSavedAction(reduxStore, definition.entityId, parameters);
}

const NO_PREVIEW_RUN_MESSAGE =
  "HTTP actions don't run in the preview of a user who isn't an admin: they return no result here and run once the app is imported.";

const storesToldOfNoPreviewRun = new WeakSet<SdkStore>();

/**
 * How the dev preview runs an HTTP action, or `undefined` outside it: an
 * admin runs it from its file in the app's repository, and anyone else runs
 * nothing, which the console says once for the page's store.
 */
export function getHttpActionPreview(
  reduxStore: SdkStore,
  entityId: string,
): HttpActionPreview | undefined {
  if (!isDataAppDev()) {
    return undefined;
  }
  if (getUserIsAdmin(reduxStore.getState())) {
    return { type: "run", loadAction: () => fetchDevHttpAction(entityId) };
  }
  if (!storesToldOfNoPreviewRun.has(reduxStore)) {
    storesToldOfNoPreviewRun.add(reduxStore);
    console.error(NO_PREVIEW_RUN_MESSAGE);
  }
  return { type: "skip" };
}

/**
 * Runs the saved HTTP action by its entity id, which the execute endpoint
 * takes untranslated. The dev preview runs it from its file for an admin, and
 * nothing, with an empty result, for anyone else.
 */
async function executeHttpAction(
  reduxStore: SdkStore,
  definition: SdkHttpActionDefinition,
  parameters: ActionParametersPayload,
  requestId: string | undefined,
): Promise<ExecuteActionResult> {
  if (isDataAppDev()) {
    // A call can come before the SDK has loaded the user, who would then be taken for a non-admin.
    const currentUser = reduxStore.dispatch(loadCurrentUser());
    await currentUser;
    currentUser.unsubscribe();
  }
  const preview = getHttpActionPreview(reduxStore, definition.entityId);
  if (preview?.type === "skip") {
    return {};
  }
  if (preview?.type === "run") {
    const action = await preview.loadAction();

    return reduxStore
      .dispatch(
        runHttpActionDefinitionMutation.initiate({
          action,
          // Forwarded unchanged: the SDK keeps the parameter bag loose, and the
          // endpoint validates the values server-side.
          parameters: parameters as HttpActionTestParameters,
        }),
      )
      .unwrap();
  }

  return executeById(
    reduxStore,
    parseActionId(definition.entityId),
    parameters,
    requestId,
  );
}

async function executeSavedAction(
  reduxStore: SdkStore,
  actionId: SdkActionId,
  parameters: ActionParametersPayload,
): Promise<ExecuteActionResult> {
  const id =
    typeof actionId === "number"
      ? actionId
      : await translateEntityId(reduxStore, "action", actionId);

  return executeById(reduxStore, id, parameters);
}

function executeById(
  reduxStore: SdkStore,
  id: WritebackActionId | BaseEntityId,
  parameters: ActionParametersPayload,
  requestId?: string,
): Promise<ExecuteActionResult> {
  return reduxStore
    .dispatch(
      executeActionMutation.initiate({
        id,
        // Forwarded unchanged: the SDK keeps the parameter bag loose, and the
        // endpoint validates the values server-side.
        parameters: parameters as ParametersForActionExecution,
        requestId,
      }),
    )
    .unwrap();
}

/**
 * Triggers a pre-existing Metabase action. The curried `(store) => fn` shape
 * mirrors `createDashboard` / `queryQuestion` so the package
 * hook can read `executeAction(reduxStore)({...})` off
 * `window.METABASE_EMBEDDING_SDK_BUNDLE`. The action runs by dispatching the
 * `metabase/api` execute-action mutation on the passed store.
 */
export const executeAction =
  (reduxStore: SdkStore) =>
  async ({
    actionId,
    parameters = {},
    requestId,
  }: ExecuteActionParams): Promise<ExecuteActionResult> => {
    if (isHttpActionDefinition(actionId)) {
      return executeHttpAction(reduxStore, actionId, parameters, requestId);
    }

    if (isActionDefinition(actionId)) {
      return executeDefinedAction(reduxStore, actionId, parameters);
    }

    if (isLegacyActionDefinition(actionId)) {
      return executeSavedAction(reduxStore, actionId.action.id, parameters);
    }

    return executeById(
      reduxStore,
      parseActionId(toRawActionId(actionId)),
      parameters,
    );
  };
