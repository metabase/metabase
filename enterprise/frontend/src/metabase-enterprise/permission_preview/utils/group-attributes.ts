import { t } from "ttag";

import type {
  Database,
  DatabaseId,
  GroupId,
  GroupTableAccessPolicy,
  Impersonation,
  PermissionDebugReasons,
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
      Object.keys(policy.attribute_remappings).forEach((attributeName) =>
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

/** The user attributes that the rules applying to one question read, from the reasons of its run check */
export function getReadAttributeNames({
  tables = [],
  impersonations = [],
  routes = [],
}: PermissionDebugReasons) {
  const sandboxes = tables.flatMap((table) => table.sandboxes);
  const enforced = [...sandboxes, ...impersonations].filter(
    (rule) => rule["enforced?"],
  );

  return new Set([
    ...enforced.flatMap((rule) =>
      "filters" in rule
        ? rule.filters.map((filter) => filter.attribute)
        : [rule.attribute],
    ),
    ...routes.map((route) => route.attribute),
  ]);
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
