import { t } from "ttag";

import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import type {
  CollectionEssentials,
  IconName,
  RemoteSyncDirtyItem,
  RemoteSyncDirtyItemKey,
  RemoteSyncEditor,
} from "metabase-types/api";

import {
  type RemoteSyncItemTable,
  getItemCollections,
  getItemSection,
  getItemTable,
  isItemCollection,
  isItemTable,
} from "../../../utils";
import { type CardTypes, type ChangeType, getChangeType } from "../change-type";
import { getEditorName } from "../utils";

export type ChangesItem = {
  key: string;
  name: string;
  entity: RemoteSyncDirtyItem | null;
  children: RemoteSyncDirtyItem[];
};

export type ChangesGroup = {
  key: string;
  icon: IconName;
  path: string[];
  collections: CollectionEssentials[];
  collectionEntity: RemoteSyncDirtyItem | null;
  items: ChangesItem[];
};

type GroupHeader = Pick<ChangesGroup, "key" | "icon" | "path" | "collections">;

function getGroupHeader(
  change: RemoteSyncDirtyItem,
  collections: CollectionEssentials[],
): GroupHeader {
  const collection = collections.at(-1);
  if (collection) {
    return {
      key: `collection-${collection.id}`,
      icon: "folder",
      path: collections.map(({ name }) => name),
      collections,
    };
  }
  const { key, icon, name } = getItemSection(change);
  return { key, icon, path: [name], collections: [] };
}

export function groupChanges(changes: RemoteSyncDirtyItem[]): ChangesGroup[] {
  const groups = new Map<string, ChangesGroup>();

  const getGroup = (
    change: RemoteSyncDirtyItem,
    collections: CollectionEssentials[],
  ) => {
    const header = getGroupHeader(change, collections);
    const group = groups.get(header.key) ?? {
      ...header,
      collectionEntity: null,
      items: [],
    };
    groups.set(header.key, group);
    return group;
  };

  const getTableItem = (group: ChangesGroup, table: RemoteSyncItemTable) => {
    const key = `table-${table.id}`;
    const existing = group.items.find((item) => item.key === key);
    if (existing) {
      return existing;
    }
    const item: ChangesItem = {
      key,
      name: table.display_name ?? table.name,
      entity: null,
      children: [],
    };
    group.items.push(item);
    return item;
  };

  changes.forEach((change, index) => {
    const collections = getItemCollections(change);
    const collection = collections.at(-1);
    const table = getItemTable(change);
    const group = getGroup(change, collections);
    if (table && isItemTable(change, table)) {
      getTableItem(group, table).entity = change;
    } else if (table) {
      getTableItem(group, table).children.push(change);
    } else if (collection && isItemCollection(change, collection)) {
      group.collectionEntity = change;
    } else {
      group.items.push({
        key: `${change.model}-${change.id}-${index}`,
        name: change.name,
        entity: change,
        children: [],
      });
    }
  });

  return [...groups.values()];
}

export type EditorGroup = {
  key: string;
  editor: RemoteSyncEditor | null;
  items: RemoteSyncDirtyItem[];
};

const UNATTRIBUTED_GROUP_KEY = "unattributed";

/**
 * The changes grouped by the people who made them, the person who changed something last first. A change that several
 * people made is in each of their groups, and the changes nobody is known to have made are in a last group with a
 * `null` editor.
 */
export function groupChangesByEditor(
  changes: RemoteSyncDirtyItem[],
): EditorGroup[] {
  const groups = new Map<string, EditorGroup>();

  changes.forEach((change) => {
    if (change.changed_by.length === 0) {
      const group = groups.get(UNATTRIBUTED_GROUP_KEY) ?? {
        key: UNATTRIBUTED_GROUP_KEY,
        editor: null,
        items: [],
      };
      group.items.push(change);
      groups.set(UNATTRIBUTED_GROUP_KEY, group);
      return;
    }

    change.changed_by.forEach((editor) => {
      const key = `user-${editor.id}`;
      const group = groups.get(key) ?? { key, editor, items: [] };
      if (editor.last_changed_at > (group.editor?.last_changed_at ?? "")) {
        group.editor = editor;
      }
      group.items.push(change);
      groups.set(key, group);
    });
  });

  return [...groups.values()].sort((a, b) => {
    if (a.editor == null || b.editor == null) {
      return a.editor == null ? 1 : -1;
    }
    return b.editor.last_changed_at.localeCompare(a.editor.last_changed_at);
  });
}

export type ChangesTreeNodeData = {
  change: RemoteSyncDirtyItem | null;
  editor?: RemoteSyncEditor | null;
};

export type ChangesTreeNodeItem = ITreeNodeItem<ChangesTreeNodeData>;

type FolderNodeItem = ChangesTreeNodeItem & {
  children: ChangesTreeNodeItem[];
};

/**
 * The changes as a tree of the folders they are in. Like on GitHub, a folder that contains nothing but another folder
 * is merged with it.
 */
export function getLocationTree(
  changes: RemoteSyncDirtyItem[],
  idPrefix = "",
): ChangesTreeNodeItem[] {
  const roots: ChangesTreeNodeItem[] = [];
  const folders = new Map<string, FolderNodeItem>();

  const getFolder = (
    siblings: ChangesTreeNodeItem[],
    key: string,
    name: string,
    icon: IconName,
  ) => {
    const id = `${idPrefix}${key}`;
    const existing = folders.get(id);
    if (existing) {
      return existing;
    }
    const folder: FolderNodeItem = {
      id,
      name,
      icon,
      children: [],
      data: { change: null },
    };
    folders.set(id, folder);
    siblings.push(folder);
    return folder;
  };

  const getFile = (
    change: RemoteSyncDirtyItem,
    name = change.name,
  ): ChangesTreeNodeItem => ({
    id: `${idPrefix}change-${change.key}`,
    name,
    icon: "file_changed",
    data: { change },
  });

  groupChanges(changes).forEach((group) => {
    let siblings = roots;
    if (group.collections.length > 0) {
      group.collections.forEach(({ id, name }) => {
        siblings = getFolder(
          siblings,
          `collection-${id}`,
          name,
          group.icon,
        ).children;
      });
    } else {
      siblings = getFolder(
        siblings,
        group.key,
        group.path.join(" / "),
        group.icon,
      ).children;
    }

    if (group.collectionEntity) {
      siblings.push(getFile(group.collectionEntity, t`Collection settings`));
    }
    group.items.forEach((item) => {
      if (item.children.length === 0) {
        if (item.entity) {
          siblings.push(getFile(item.entity));
        }
        return;
      }
      const table = getFolder(siblings, item.key, item.name, "table");
      if (item.entity) {
        table.children.push(getFile(item.entity, t`Table settings`));
      }
      table.children.push(...item.children.map((child) => getFile(child)));
    });
  });

  return sortNodes(roots.map(mergeSingleFolders));
}

function mergeSingleFolders(node: ChangesTreeNodeItem): ChangesTreeNodeItem {
  if (!node.children) {
    return node;
  }
  const children = sortNodes(node.children.map(mergeSingleFolders));
  const [child] = children;
  if (
    children.length === 1 &&
    child.children &&
    node.icon === "folder" &&
    child.icon === "folder"
  ) {
    return { ...child, name: `${node.name} / ${child.name}` };
  }
  return { ...node, children };
}

function sortNodes(nodes: ChangesTreeNodeItem[]): ChangesTreeNodeItem[] {
  return [...nodes].sort(
    (a, b) =>
      Number(b.children != null) - Number(a.children != null) ||
      a.name.localeCompare(b.name),
  );
}

type ChangesFilters = {
  query: string;
  types: ChangeType[];
  cardTypes: CardTypes;
};

/**
 * The changes of one of the `types`, or of any when it is empty, whose name, or the name of a folder or table they are
 * in, contains `query`, ignoring case.
 */
export function filterChanges(
  changes: RemoteSyncDirtyItem[],
  { query, types, cardTypes }: ChangesFilters,
): RemoteSyncDirtyItem[] {
  const lowerCaseQuery = query.toLowerCase();
  return changes.filter((change) => {
    if (types.length > 0 && !types.includes(getChangeType(change, cardTypes))) {
      return false;
    }
    const collections = getItemCollections(change);
    const table = getItemTable(change);
    return [
      change.name,
      ...(collections.length > 0
        ? collections.map(({ name }) => name)
        : [getItemSection(change).name]),
      ...(table ? [table.display_name ?? table.name] : []),
    ].some((name) => name.toLowerCase().includes(lowerCaseQuery));
  });
}

/** The changes as a tree with a folder for each person, holding the tree of the locations they changed. */
export function getPersonTree(
  changes: RemoteSyncDirtyItem[],
): ChangesTreeNodeItem[] {
  return groupChangesByEditor(changes).map(({ key, editor, items }) => ({
    id: key,
    name: editor ? getEditorName(editor) : t`No recorded editor`,
    icon: "person",
    children: getLocationTree(items, `${key}/`),
    data: { change: null, editor },
  }));
}

/** The first node that `predicate` accepts, in the order the tree shows them. */
export function findChangeNode(
  nodes: ChangesTreeNodeItem[],
  predicate: (change: RemoteSyncDirtyItem) => boolean = () => true,
): ChangesTreeNodeItem | undefined {
  for (const node of nodes) {
    if (node.data?.change && predicate(node.data.change)) {
      return node;
    }
    const descendant = findChangeNode(node.children ?? [], predicate);
    if (descendant) {
      return descendant;
    }
  }
}

/**
 * The node to highlight for the selected change. In the person tree a change can be there more than once, so the node
 * that was clicked wins over the first one.
 */
export function getSelectedNodeId(
  nodes: ChangesTreeNodeItem[],
  selectedKey: RemoteSyncDirtyItemKey | undefined,
  clickedNodeId: ChangesTreeNodeItem["id"] | null,
): ChangesTreeNodeItem["id"] | undefined {
  const matches = (change: RemoteSyncDirtyItem) => change.key === selectedKey;
  const hasClickedNode = (items: ChangesTreeNodeItem[]): boolean =>
    items.some(
      (node) =>
        (node.id === clickedNodeId &&
          node.data?.change != null &&
          matches(node.data.change)) ||
        hasClickedNode(node.children ?? []),
    );

  return clickedNodeId != null && hasClickedNode(nodes)
    ? clickedNodeId
    : findChangeNode(nodes, matches)?.id;
}
