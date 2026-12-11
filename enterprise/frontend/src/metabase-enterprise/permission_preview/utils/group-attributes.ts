import { t } from "ttag";

import type {
  Database,
  DatabaseId,
  GroupId,
  GroupTableAccessPolicy,
  Impersonation,
} from "metabase-types/api";

/** A kind of rule that reads an attribute */
type AttributeUse = "sandbox" | "impersonation" | "routing";

export interface GroupAttribute {
  name: string;
  uses: AttributeUse[];
}

interface GroupAttributeSources {
  groupIds: ReadonlySet<GroupId>;
  policies: GroupTableAccessPolicy[];
  impersonations: Impersonation[];
  databases: Database[];
  /** The databases those groups can view: routing belongs to a database, so it only matters where they can query */
  viewableDatabaseIds: ReadonlySet<DatabaseId>;
}

/**
 * The user attributes the rules of some groups read, in the order the rules are
 * read: row and column security, connection impersonation, database routing.
 * Attributes that start with `@` are Metabase's own and are left out.
 */
export function getGroupAttributes({
  groupIds,
  policies,
  impersonations,
  databases,
  viewableDatabaseIds,
}: GroupAttributeSources): GroupAttribute[] {
  const attributes = new Map<string, Set<AttributeUse>>();

  function addUse(attributeName: string, use: AttributeUse) {
    if (attributeName.startsWith("@")) {
      return;
    }
    const uses = attributes.get(attributeName) ?? new Set<AttributeUse>();
    attributes.set(attributeName, uses.add(use));
  }

  policies
    .filter((policy) => groupIds.has(policy.group_id))
    .forEach((policy) =>
      // a policy that filters by a saved question can have no remappings: the API sends null
      Object.keys(policy.attribute_remappings || {}).forEach((attributeName) =>
        addUse(attributeName, "sandbox"),
      ),
    );

  impersonations
    .filter((impersonation) => groupIds.has(impersonation.group_id))
    .forEach((impersonation) =>
      addUse(impersonation.attribute, "impersonation"),
    );

  databases.forEach((database) => {
    if (
      database.router_user_attribute &&
      viewableDatabaseIds.has(database.id)
    ) {
      addUse(database.router_user_attribute, "routing");
    }
  });

  return [...attributes].map(([name, uses]) => ({ name, uses: [...uses] }));
}

/** The sentence that says which kind of rule reads an attribute. */
export function getUseDescription(use: AttributeUse) {
  switch (use) {
    case "sandbox":
      return t`Used by row and column security`;
    case "impersonation":
      return t`Used by connection impersonation`;
    case "routing":
      return t`Used by database routing`;
  }
}
