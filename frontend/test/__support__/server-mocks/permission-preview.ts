import fetchMock from "fetch-mock";

import type {
  PermissionDebugAction,
  PermissionDebugAnswer,
} from "metabase-types/api";

/** One answer, or its failing status, per check of `/api/ee/permission_debug` */
export function setupPermissionDebugEndpoints(
  answers: Partial<
    Record<
      PermissionDebugAction,
      PermissionDebugAnswer | Promise<PermissionDebugAnswer> | number
    >
  >,
) {
  Object.entries(answers).forEach(([actionType, answer]) => {
    fetchMock.get({
      name: `permission-debug-${actionType}`,
      url: "path:/api/ee/permission_debug",
      query: { action_type: actionType },
      response: answer,
    });
  });
}
