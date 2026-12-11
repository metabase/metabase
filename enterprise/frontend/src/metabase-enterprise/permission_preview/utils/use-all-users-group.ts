import { useListPermissionsGroupsQuery } from "metabase/api";

/**
 * The All Users group, `undefined` while the groups load. A group's stand-in is
 * in the group and in this one, nothing else.
 */
export function useAllUsersGroup() {
  const { data: groups = [] } = useListPermissionsGroupsQuery({});

  return groups.find(
    (group) => group.magic_group_type === "all-internal-users",
  );
}
