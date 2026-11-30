import { useListPermissionsGroupsQuery } from "metabase/api";
import type { GroupInfo } from "metabase-types/api";

/**
 * The magic group of a group's kind, `undefined` while the groups load. A
 * group's stand-in is in that group and in this one, nothing else.
 */
export function useMagicGroup(group: GroupInfo) {
  const { data: groups = [] } = useListPermissionsGroupsQuery({});
  const magicGroupType = group.is_tenant_group
    ? "all-external-users"
    : "all-internal-users";

  return groups.find((other) => other.magic_group_type === magicGroupType);
}
