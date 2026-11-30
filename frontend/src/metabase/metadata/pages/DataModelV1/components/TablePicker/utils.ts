import {
  type ConformanceGroupEntriesByDatabase,
  type ConformanceSchemaGroupEntry,
  type ConformanceTableGroupEntry,
  getSchemaGroupKey,
  getTableGroupKey,
} from "metabase/plugins";
import { UNNAMED_SCHEMA_NAME } from "metabase-lib/v1/metadata/utils/schema";
import type { DatabaseId } from "metabase-types/api";

import { CHILD_TYPES } from "./constants";
import type {
  DatabaseNode,
  ExpandedState,
  FlatItem,
  FlatItemType,
  GroupItem,
  ItemType,
  NodeKey,
  RootNode,
  SchemaNode,
  TreeNode,
  TreePath,
} from "./types";

export function hasChildren(type: FlatItemType): boolean {
  return type !== "table" && type !== "table-group";
}

// Whether a node's children have finished fetching. Only database and schema
// nodes load their children lazily, so only they carry the `loaded` flag.
function isLoaded(node: TreeNode): boolean {
  return (
    (node.type === "database" || node.type === "schema") && node.loaded === true
  );
}

// Returns a new state object with all the nodes along the path expanded.
export function expandPath(
  state: ExpandedState,
  path: TreePath,
): ExpandedState {
  return {
    ...state,
    [toKey({
      ...path,
      tableId: undefined,
    })]: true,
    [toKey({
      ...path,
      tableId: undefined,
      schemaName: undefined,
    })]: true,
    [toKey({
      ...path,
      tableId: undefined,
      schemaName: undefined,
      databaseId: undefined,
    })]: true,
  };
}

/**
 * Convert a TreeNode into a flat list of items
 * that can easily be rendered using virtualization.
 *
 * This does other things like removing nameless schemas
 * from the tree and adding loading nodes.
 */
export function flatten(
  node: TreeNode,
  opts: {
    addLoadingNodes?: boolean;
    isExpanded?: (key: string) => boolean;
    isSingleSchema?: boolean;
    level?: number;
    parent?: NodeKey;
    canFlattenSingleSchema?: boolean;
    /** Adds the Conformance Group entries of each database to its loaded lists. */
    groupEntriesByDatabase?: ConformanceGroupEntriesByDatabase;
  } = {},
): FlatItem[] {
  const {
    addLoadingNodes,
    isExpanded,
    isSingleSchema,
    canFlattenSingleSchema,
    groupEntriesByDatabase,
    level = 0,
    parent,
  } = opts;
  if (node.type === "root") {
    // root node doesn't render a title and is always expanded
    if (addLoadingNodes && node.children.length === 0) {
      return [
        loadingItem("database", level),
        loadingItem("database", level),
        loadingItem("database", level),
      ];
    }
    return sort(node.children).flatMap((child) => flatten(child, opts));
  }

  if (
    node.type === "schema" &&
    (node.label === UNNAMED_SCHEMA_NAME ||
      (isSingleSchema && canFlattenSingleSchema))
  ) {
    // Hide nameless schemas in the tree
    return [
      ...getTableGroupItems(node, level, parent, groupEntriesByDatabase),
      ...sort(node.children).flatMap((child) =>
        flatten(child, {
          ...opts,
          level,
          parent,
        }),
      ),
    ];
  }

  if (typeof isExpanded === "function" && !isExpanded(node.key)) {
    return [{ ...node, level, parent }];
  }

  if (addLoadingNodes && node.children.length === 0) {
    const childType = CHILD_TYPES[node.type];
    if (!childType) {
      return [{ ...node, level, parent }];
    }
    if (isLoaded(node)) {
      // Children have been fetched and there genuinely are none (e.g. an empty
      // database). Show an "Empty" placeholder rather than a forever skeleton.
      return [
        { ...node, isExpanded: true, level, parent },
        emptyItem(childType, level + 1, node),
      ];
    }
    return [
      { ...node, isExpanded: true, level, parent },
      loadingItem(childType, level + 1, node),
    ];
  }

  const groupItems = getGroupItemsOfNode(
    node,
    level + 1,
    isExpanded,
    groupEntriesByDatabase,
  );

  return [
    { ...node, isExpanded: true, level, parent },
    ...groupItems,
    ...sort(node.children).flatMap((child) =>
      flatten(child, {
        ...opts,
        level: level + 1,
        parent: node.key,
        isSingleSchema: node.type === "database" && node.children.length === 1,
      }),
    ),
  ];
}

/** The group entries that come first in the child list of an expanded database or schema. */
function getGroupItemsOfNode(
  node: TreeNode,
  level: number,
  isExpanded: ((key: string) => boolean) | undefined,
  groupEntriesByDatabase: ConformanceGroupEntriesByDatabase | undefined,
): FlatItem[] {
  if (node.type === "database") {
    return getSchemaGroupItems(node, level, isExpanded, groupEntriesByDatabase);
  }
  if (node.type === "schema") {
    return getTableGroupItems(node, level, node.key, groupEntriesByDatabase);
  }
  return [];
}

function getSchemaGroupItems(
  database: DatabaseNode,
  level: number,
  isExpanded: ((key: string) => boolean) | undefined,
  groupEntriesByDatabase: ConformanceGroupEntriesByDatabase | undefined,
): FlatItem[] {
  const { databaseId } = database.value;
  const schemaGroups =
    groupEntriesByDatabase?.get(databaseId)?.schemaGroups ?? [];

  return schemaGroups.flatMap((entry) => {
    const item = schemaGroupItem(databaseId, entry, level, database.key);
    if (typeof isExpanded === "function" && !isExpanded(item.key)) {
      return [item];
    }
    return [
      { ...item, isExpanded: true },
      ...entry.tableGroups.map((tableGroup) =>
        tableGroupItem(databaseId, tableGroup, level + 1, item.key),
      ),
    ];
  });
}

function getTableGroupItems(
  schema: SchemaNode,
  level: number,
  parent: NodeKey | undefined,
  groupEntriesByDatabase: ConformanceGroupEntriesByDatabase | undefined,
): FlatItem[] {
  const { databaseId, schemaName } = schema.value;
  const tableGroups =
    groupEntriesByDatabase
      ?.get(databaseId)
      ?.tableGroupsBySchema.get(schemaName) ?? [];

  return tableGroups.map((entry) =>
    tableGroupItem(databaseId, entry, level, parent),
  );
}

function schemaGroupItem(
  databaseId: DatabaseId,
  entry: ConformanceSchemaGroupEntry,
  level: number,
  parent: NodeKey,
): GroupItem {
  return {
    type: "schema-group",
    key: getSchemaGroupKey(databaseId, entry.label),
    label: entry.label,
    countLabel: entry.countLabel,
    level,
    parent,
    value: { databaseId },
  };
}

function tableGroupItem(
  databaseId: DatabaseId,
  entry: ConformanceTableGroupEntry,
  level: number,
  parent: NodeKey | undefined,
): GroupItem {
  return {
    type: "table-group",
    key: getTableGroupKey(entry.groupId),
    label: entry.label,
    countLabel: entry.countLabel,
    level,
    parent,
    value: {
      databaseId,
      schemaName: entry.canonicalSchemaName,
      tableId: entry.canonicalTableId,
      groupId: entry.groupId,
    },
  };
}

export function sort(nodes: TreeNode[]): TreeNode[] {
  return Array.from(nodes).sort((a, b) => {
    return a.label.localeCompare(b.label);
  });
}

/**
 * Merge two TreeNodes together.
 */
export function merge(
  a: TreeNode | undefined,
  b: TreeNode | undefined,
): TreeNode {
  if (!a) {
    if (!b) {
      throw new Error("Both a and b are undefined");
    }
    return b;
  }
  if (!b) {
    return a;
  }

  const len = Math.max(a.children.length, b.children.length);
  const children = [];

  for (let index = 0; index < len; index++) {
    const aa = a.children?.[index];
    const bb = b.children?.[index];
    children.push(merge(aa, bb));
  }

  return {
    ...a,
    ...b,
    // @ts-expect-error: we can't type the child node here correctly
    // without checking all the combinations, just assume we are right.
    children,
  };
}

/**
 * Create a unique key for a TreePath
 */
export function toKey({ databaseId, schemaName, tableId }: TreePath) {
  return JSON.stringify([databaseId, schemaName, tableId]);
}

type Optional<T, K extends keyof T> = Omit<T, K> & Partial<Pick<T, K>>;

export function node<T extends TreeNode>(
  x: Optional<T, "key" | "children">,
): T {
  // Unjustified type cast. FIXME
  return {
    ...x,
    key: toKey(x.value),
    children: x.children ?? [],
  } as T;
}

export function rootNode(children: DatabaseNode[] = []): RootNode {
  return node<RootNode>({
    type: "root",
    label: "",
    value: {},
    children,
  });
}

export function loadingItem(
  type: ItemType,
  level: number,
  parent?: TreeNode,
): FlatItem {
  return {
    type,
    level,
    value: parent?.type === "root" ? undefined : parent?.value,
    parent: parent?.type === "root" ? undefined : parent?.key,
    isLoading: true,
    key: Math.random().toString(),
  };
}

export function emptyItem(
  type: ItemType,
  level: number,
  parent?: TreeNode,
): FlatItem {
  return {
    type,
    level,
    value: parent?.type === "root" ? undefined : parent?.value,
    parent: parent?.type === "root" ? undefined : parent?.key,
    isEmpty: true,
    // Stable key (one empty placeholder per parent) so it isn't remounted.
    key: `${parent?.key ?? "root"}:empty`,
  };
}
