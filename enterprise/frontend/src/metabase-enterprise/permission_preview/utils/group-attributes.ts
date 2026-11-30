import { t } from "ttag";

import type {
  Database,
  DatabaseId,
  GroupId,
  GroupTableAccessPolicy,
  Impersonation,
} from "metabase-types/api";

import { formatList } from "./format-list";

interface AttributeUse {
  kind: "sandbox" | "impersonation" | "routing";
  names: string[];
}

export interface GroupAttribute {
  name: string;
  uses: AttributeUse[];
}

interface GroupAttributeSources {
  groupId: GroupId;
  policies: GroupTableAccessPolicy[];
  impersonations: Impersonation[];
  databases: Database[];
  /** The databases the group can view: routing belongs to a database, so it only matters where they can query */
  viewableDatabaseIds: ReadonlySet<DatabaseId>;
}

/**
 * The user attributes the rules of a group read, in the order the rules are
 * read: row and column security, connection impersonation, database routing.
 * Attributes that start with `@` are Metabase's own and are left out.
 */
export function getGroupAttributes({
  groupId,
  policies,
  impersonations,
  databases,
  viewableDatabaseIds,
}: GroupAttributeSources): GroupAttribute[] {
  const attributes = new Map<string, AttributeUse[]>();

  function addUse(
    attributeName: string,
    kind: AttributeUse["kind"],
    ruleTargetName: string | undefined,
  ) {
    if (attributeName.startsWith("@")) {
      return;
    }
    const uses = attributes.get(attributeName) ?? [];
    let use = uses.find((other) => other.kind === kind);
    if (!use) {
      use = { kind, names: [] };
      uses.push(use);
    }
    if (ruleTargetName) {
      use.names.push(ruleTargetName);
    }
    attributes.set(attributeName, uses);
  }

  const tableNames = new Map(
    databases.flatMap((database) =>
      (database.tables ?? []).map((table) => [table.id, table.display_name]),
    ),
  );
  const databaseNames = new Map(
    databases.map((database) => [database.id, database.name]),
  );

  // the endpoint lists every group's policies even when asked for one group
  policies
    .filter((policy) => policy.group_id === groupId)
    .forEach((policy) =>
      Object.keys(policy.attribute_remappings).forEach((attributeName) =>
        addUse(attributeName, "sandbox", tableNames.get(policy.table_id)),
      ),
    );

  impersonations
    .filter((impersonation) => impersonation.group_id === groupId)
    .forEach((impersonation) =>
      addUse(
        impersonation.attribute,
        "impersonation",
        databaseNames.get(impersonation.db_id),
      ),
    );

  databases.forEach((database) => {
    if (
      database.router_user_attribute &&
      viewableDatabaseIds.has(database.id)
    ) {
      addUse(database.router_user_attribute, "routing", database.name);
    }
  });

  return [...attributes].map(([name, uses]) => ({ name, uses }));
}

/** The sentence that names the rules of one kind that read an attribute. */
export function getUseDescription({ kind, names }: AttributeUse) {
  const list = formatList(names);

  switch (kind) {
    case "sandbox":
      return t`Used by row and column security on ${list}`;
    case "impersonation":
      return t`Used by connection impersonation on ${list}`;
    case "routing":
      return t`Used by database routing on ${list}`;
  }
}
