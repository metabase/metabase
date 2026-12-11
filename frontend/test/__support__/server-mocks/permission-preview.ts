import fetchMock from "fetch-mock";

import type {
  PermissionDebugAction,
  PermissionDebugAnswer,
  User,
} from "metabase-types/api";

/** `/api/ee/permission_debug/preview/users`: the users of each tenancy, a page at a time, as the server answers */
export function setupPreviewableUsersEndpoint({
  internalUsers,
  tenantUsers = [],
}: {
  internalUsers: User[];
  tenantUsers?: User[];
}) {
  fetchMock.get("path:/api/ee/permission_debug/preview/users", ({ url }) => {
    const params = new URL(url).searchParams;
    const users =
      params.get("tenancy") === "external" ? tenantUsers : internalUsers;
    const limit = Number(params.get("limit") ?? users.length);
    const offset = Number(params.get("offset") ?? 0);
    return {
      data: users.slice(offset, offset + limit),
      total: users.length,
      limit,
      offset,
    };
  });
}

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
