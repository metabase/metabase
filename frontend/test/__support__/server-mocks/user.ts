import fetchMock from "fetch-mock";

import type {
  ForcePasswordResetResponse,
  User,
  UserAttributeKey,
  UserId,
  UserListResult,
} from "metabase-types/api";

export function setupUserEndpoints(user: UserListResult) {
  fetchMock.get(`path:/api/user/${user.id}`, user);
  fetchMock.put(`path:/api/user/${user.id}`, user);
}

export function setupPasswordResetUrlEndpoint(
  userId: UserId,
  resetUrl = `http://localhost:3000/auth/reset_password/${userId}_token`,
) {
  fetchMock.post(`path:/api/user/${userId}/password-reset-url`, {
    password_reset_url: resetUrl,
  });
}

export function setupForcePasswordResetEndpoint(
  response: ForcePasswordResetResponse,
) {
  fetchMock.post("path:/api/user/force-password-reset", response);
}

export function setupUpdatePasswordEndpoint(userId: UserId) {
  fetchMock.put(`path:/api/user/${userId}/password`, {});
}

export function setupDisconnectSlackEndpoint(
  userId: UserId,
  {
    status = 204,
    body,
    delay = 0,
  }: {
    status?: number;
    body?: { message: string };
    delay?: number;
  } = {},
) {
  fetchMock.delete(
    `path:/api/user/${userId}/slack`,
    { status, body },
    { delay },
  );
}

type SetupUsersEndpointsOpts = {
  /**
   * Listed only when the request's `tenancy` asks for tenant users, as the API does. The other
   * users are listed for every request, `tenancy=external` included.
   */
  tenantUsers?: UserListResult[];
};

export function setupUsersEndpoints(
  users: UserListResult[],
  { tenantUsers = [] }: SetupUsersEndpointsOpts = {},
) {
  [...users, ...tenantUsers].forEach((user) => setupUserEndpoints(user));
  return fetchMock.get("path:/api/user", ({ url }) => {
    const tenancy = new URL(url).searchParams.get("tenancy");
    const includesTenantUsers = tenancy === "all" || tenancy === "external";
    const data = includesTenantUsers ? [...users, ...tenantUsers] : users;
    return { data, total: data.length };
  });
}

export function setupCurrentUserEndpoint(user: User) {
  return fetchMock.get("path:/api/user/current", user);
}

export function setupUserAttributesEndpoint(
  attributes: UserAttributeKey[],
  {
    responseGate,
  }: {
    /** The response waits until this promise settles. */
    responseGate?: Promise<unknown>;
  } = {},
) {
  fetchMock.get(
    `path:/api/mt/user/attributes`,
    responseGate ? () => responseGate.then(() => attributes) : attributes,
  );
}

export function setupUserAttributesEndpointError(status: number) {
  fetchMock.get(`path:/api/mt/user/attributes`, status);
}

export function setupUserRecipientsEndpoint({
  users,
}: {
  users: UserListResult[];
}) {
  fetchMock.get("path:/api/user/recipients", { data: users });
}
