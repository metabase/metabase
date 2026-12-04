import fetchMock, { type CallLog } from "fetch-mock";

import type {
  Group,
  GroupInfo,
  ListUserMembershipsResponse,
  Member,
  Membership,
  User,
} from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

type PeopleStoreOpts = {
  users: User[];
  /**
   * Include the "all-internal-users" group to add every user to it, and the
   * "admin" group to make a user created in it a superuser.
   */
  groups: GroupInfo[];
  memberships?: Pick<Membership, "user_id" | "group_id">[];
};

const MAX_GROUP_NAME_LENGTH = 255;

/**
 * An in-memory stand-in for the user, group and membership endpoints. Every
 * handler branches on the request and changes the stored data itself, so the
 * UI only shows a change after the request that makes it. It answers the
 * validation errors of the backend: an email that is already in use, a blank
 * first name and a group name that is too long.
 */
export function setupPeopleStoreEndpoints({
  users: initialUsers,
  groups: initialGroups,
  memberships: initialMemberships = [],
}: PeopleStoreOpts) {
  const allUsersGroupId = initialGroups.find(
    (group) => group.magic_group_type === "all-internal-users",
  )?.id;
  const adminGroupId = initialGroups.find(
    (group) => group.magic_group_type === "admin",
  )?.id;
  let users = [...initialUsers];
  let groups = [...initialGroups];
  let nextMembershipId = 1;
  let memberships: Membership[] = [
    ...(allUsersGroupId == null
      ? []
      : users.map((user) => ({ user_id: user.id, group_id: allUsersGroupId }))),
    ...initialMemberships,
  ].map((membership) => ({
    ...membership,
    membership_id: nextMembershipId++,
    is_group_manager: false,
  }));

  const activeUserIds = () =>
    new Set(users.filter((user) => user.is_active).map((user) => user.id));

  const getMembers = (groupId: number): Member[] =>
    memberships
      .filter(
        (membership) =>
          membership.group_id === groupId &&
          activeUserIds().has(membership.user_id),
      )
      .flatMap((membership) => {
        const user = users.find(({ id }) => id === membership.user_id);
        return user
          ? [
              {
                ...membership,
                email: user.email,
                first_name: user.first_name ?? "",
                last_name: user.last_name ?? "",
                is_superuser: user.is_superuser,
              },
            ]
          : [];
      });

  const getGroupNameError = (name: string | undefined) =>
    (name?.length ?? 0) > MAX_GROUP_NAME_LENGTH
      ? { status: 400, body: { message: "Group name is too long" } }
      : undefined;

  fetchMock.get("path:/api/user", (call) => {
    const params = new URL(call.url).searchParams;
    const query = params.get("query")?.toLowerCase() ?? "";
    const status = params.get("status");
    const includeDeactivated = params.get("include_deactivated") === "true";
    const limit = params.get("limit");
    const offset = Number(params.get("offset") ?? 0);

    const matches = users
      .filter((user) => {
        if (status === "deactivated") {
          return !user.is_active;
        }
        return includeDeactivated || user.is_active;
      })
      .filter(
        (user) =>
          user.common_name.toLowerCase().includes(query) ||
          user.email.toLowerCase().includes(query),
      );

    return {
      data:
        limit == null ? matches : matches.slice(offset, offset + Number(limit)),
      total: matches.length,
    };
  });

  fetchMock.get("express:/api/user/:id", (call) => {
    const user = users.find(({ id }) => id === getId(call));
    return user ?? 404;
  });

  fetchMock.post("path:/api/user", (call) => {
    const body = parseBody(call);
    const email = getString(body, "email") ?? "";
    const isEmailInUse = users.some(
      (user) => user.email.toLowerCase() === email.toLowerCase(),
    );
    if (isEmailInUse) {
      return {
        status: 400,
        body: { errors: { email: "Email address already in use." } },
      };
    }

    const groupIds = getGroupIds(body);
    const names = {
      first_name: getString(body, "first_name") ?? null,
      last_name: getString(body, "last_name") ?? null,
    };
    const user = createMockUser({
      ...names,
      id: Math.max(...users.map(({ id }) => id)) + 1,
      email,
      common_name: getFullName(names) || email,
      is_superuser: adminGroupId != null && groupIds.includes(adminGroupId),
      login_attributes: getLoginAttributes(body),
    });
    users = [...users, user];
    memberships = [
      ...memberships,
      ...groupIds.flatMap((groupId) =>
        groupId == null
          ? []
          : [
              {
                user_id: user.id,
                group_id: groupId,
                membership_id: nextMembershipId++,
                is_group_manager: false,
              },
            ],
      ),
    ];
    return user;
  });

  fetchMock.put("express:/api/user/:id", (call) => {
    const body = parseBody(call);
    const firstName = getString(body, "first_name");
    if (firstName != null && firstName.trim() === "") {
      return {
        status: 400,
        body: {
          errors: { first_name: "value must be a non-blank string." },
        },
      };
    }
    users = users.map((user) => {
      if (user.id !== getId(call)) {
        return user;
      }
      const updated = {
        ...user,
        first_name: firstName ?? null,
        last_name: getString(body, "last_name") ?? null,
        email: getString(body, "email") ?? user.email,
        login_attributes: getLoginAttributes(body) ?? user.login_attributes,
      };
      return { ...updated, common_name: getFullName(updated) };
    });
    return users.find(({ id }) => id === getId(call)) ?? 404;
  });

  fetchMock.delete("express:/api/user/:id", (call) => {
    users = users.map((user) =>
      user.id === getId(call) ? { ...user, is_active: false } : user,
    );
    return { success: true };
  });

  fetchMock.put("express:/api/user/:id/reactivate", (call) => {
    users = users.map((user) =>
      user.id === getId(call) ? { ...user, is_active: true } : user,
    );
    return users.find(({ id }) => id === getId(call)) ?? 404;
  });

  fetchMock.get("path:/api/permissions/group", (call) => {
    const params = new URL(call.url).searchParams;
    const limit = params.get("limit");
    const offset = Number(params.get("offset") ?? 0);
    const result = groups.map((group) => ({
      ...group,
      member_count: getMembers(group.id).length,
    }));
    // The backend pages the list as soon as `limit` or `offset` is sent.
    const isPaged = limit != null || params.has("offset");
    return isPaged
      ? result.slice(offset, offset + Number(limit ?? 50))
      : result;
  });

  fetchMock.get("express:/api/permissions/group/:id", (call): Group | 404 => {
    const group = groups.find(({ id }) => id === getId(call));
    return group ? { ...group, members: getMembers(group.id) } : 404;
  });

  fetchMock.post("path:/api/permissions/group", (call) => {
    const name = getString(parseBody(call), "name") ?? "";
    const error = getGroupNameError(name);
    if (error) {
      return error;
    }
    const group: GroupInfo = {
      id: Math.max(...groups.map(({ id }) => id)) + 1,
      name,
      magic_group_type: null,
    };
    groups = [...groups, group];
    return group;
  });

  fetchMock.put("express:/api/permissions/group/:id", (call) => {
    const name = getString(parseBody(call), "name");
    const error = getGroupNameError(name);
    if (error) {
      return error;
    }
    groups = groups.map((group) =>
      group.id === getId(call) && name != null ? { ...group, name } : group,
    );
    return groups.find(({ id }) => id === getId(call)) ?? 404;
  });

  fetchMock.delete("express:/api/permissions/group/:id", (call) => {
    groups = groups.filter(({ id }) => id !== getId(call));
    return 204;
  });

  fetchMock.get("path:/api/permissions/membership", () =>
    memberships.reduce<ListUserMembershipsResponse>(
      (byUser, membership) => ({
        ...byUser,
        [membership.user_id]: [
          ...(byUser[membership.user_id] ?? []),
          membership,
        ],
      }),
      {},
    ),
  );

  fetchMock.post("path:/api/permissions/membership", (call) => {
    const body = parseBody(call);
    const userId = getNumber(body, "user_id");
    const groupId = getNumber(body, "group_id");
    if (userId == null || groupId == null) {
      return 400;
    }
    memberships = [
      ...memberships,
      {
        user_id: userId,
        group_id: groupId,
        membership_id: nextMembershipId++,
        is_group_manager: false,
      },
    ];
    return getMembers(groupId);
  });

  fetchMock.delete("express:/api/permissions/membership/:id", (call) => {
    memberships = memberships.filter(
      ({ membership_id }) => membership_id !== getId(call),
    );
    return 204;
  });

  return {
    getMembershipId: (userId: number, groupId: number) =>
      memberships.find(
        (membership) =>
          membership.user_id === userId && membership.group_id === groupId,
      )?.membership_id,
  };
}

function getFullName({
  first_name,
  last_name,
}: Pick<User, "first_name" | "last_name">) {
  return [first_name, last_name].filter(Boolean).join(" ");
}

function parseBody(call: CallLog): unknown {
  return JSON.parse(String(call.options.body ?? "{}"));
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function getString(value: unknown, key: string) {
  const field = isRecord(value) ? value[key] : undefined;
  return typeof field === "string" ? field : undefined;
}

function getNumber(value: unknown, key: string) {
  const field = isRecord(value) ? value[key] : undefined;
  return typeof field === "number" ? field : undefined;
}

function getGroupIds(value: unknown) {
  const field = isRecord(value) ? value.user_group_memberships : undefined;
  return Array.isArray(field)
    ? field.map((membership) => getNumber(membership, "id"))
    : [];
}

function getId(call: CallLog) {
  return Number(call.expressParams?.id);
}

function getLoginAttributes(value: unknown) {
  const field = isRecord(value) ? value.login_attributes : undefined;
  return isRecord(field)
    ? Object.fromEntries(
        Object.entries(field).filter(
          (entry): entry is [string, string] => typeof entry[1] === "string",
        ),
      )
    : null;
}
