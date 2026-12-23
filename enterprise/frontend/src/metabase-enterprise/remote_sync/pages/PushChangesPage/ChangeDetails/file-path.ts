import type {
  RemoteSyncChangeDiff,
  RemoteSyncDirtyItem,
} from "metabase-types/api";

import {
  getItemCollections,
  getItemTable,
  isItemCollection,
} from "../../../utils";

type FileContents = Pick<RemoteSyncChangeDiff, "before" | "after">;

/**
 * The path that a new item will likely have in the repository, or `null` when it can't be told.
 *
 * PROTOTYPE: mocked. The API has no path for an item that isn't in the repository yet, so this rebuilds the layout that
 * a serialization export has. It misses what only the export knows, such as a renamed collection that keeps its old
 * folder, or the suffix that sets two files with the same name apart. In production the API should return it.
 */
export function getNewFilePath(
  item: RemoteSyncDirtyItem,
  contents: FileContents,
): string | null {
  switch (item.model) {
    case "card":
    case "collection":
    case "dashboard":
    case "document": {
      const folders = getItemCollections(item)
        .filter((collection) => !isItemCollection(item, collection))
        .map(({ name }) => name);
      return getPath(["collections", "main", ...folders, item.name]);
    }
    case "segment":
      return getTableFilePath(item, contents, ["segments", item.name]);
    case "measure":
      return getTableFilePath(item, contents, ["measures", item.name]);
    case "tableusersettings": {
      const table = getItemTable(item);
      return (
        table &&
        getTableFilePath(item, contents, [`${table.name}___tableusersettings`])
      );
    }
    case "fieldusersettings":
    case "dimension": {
      const field = item.data?.field;
      return field
        ? getTableFilePath(item, contents, [
            "fields",
            `${field.name}___${item.model}`,
          ])
        : null;
    }
    case "transformtag":
      return getPath(["transforms", "transform_tags", item.name]);
    case "pythonlibrary":
      return item.data ? getPath(["python_libraries", item.data.path]) : null;
    default:
      return null;
  }
}

function getTableFilePath(
  item: RemoteSyncDirtyItem,
  contents: FileContents,
  names: string[],
): string | null {
  const table = getItemTable(item);
  const databaseName = getDatabaseName(contents.after ?? contents.before ?? "");
  if (!table || !databaseName) {
    return null;
  }
  return getPath([
    "databases",
    databaseName,
    ...(table.schema ? ["schemas", table.schema] : []),
    "tables",
    table.name,
    ...names,
  ]);
}

/** The API has no database name for a table, but a query has it, and so does the reference to a table or a field. */
function getDatabaseName(yaml: string): string | undefined {
  const match = /^(?: {2}database: |(?:table|field)_id:\n- )(.+)$/m.exec(yaml);
  return match?.[1].replace(/^(['"])(.*)\1$/, "$2");
}

function getPath(names: string[]): string {
  return `${names.map(getFileName).join("/")}.yaml`;
}

/**
 * The path that a renamed or moved item will likely have after the push, or `null` when its file stays where it is.
 *
 * PROTOTYPE: mocked. The API only has the current path, so this changes the part of it that the rename or the move is
 * about, with the same guess as `getNewFilePath`. In production the API should return it.
 */
export function getMovedFilePath(
  item: RemoteSyncDirtyItem,
  { path, before, after }: FileContents & Pick<RemoteSyncChangeDiff, "path">,
): string | null {
  const guessedPath = getNewFilePath(item, { before, after });
  if (
    item.sync_status !== "update" ||
    !path ||
    !before ||
    !after ||
    !guessedPath
  ) {
    return null;
  }
  const isChanged = (key: string) =>
    getTopLevelLine(before, key) !== getTopLevelLine(after, key);
  const isRenamed = isChanged("name");
  const isMoved = isChanged("collection_id") || isChanged("parent_id");

  const [folder, file] = splitPath(path);
  const [guessedFolder, guessedFile] = splitPath(guessedPath);
  const newPath = `${isMoved ? guessedFolder : folder}/${isRenamed ? guessedFile : file}`;
  return newPath === path ? null : newPath;
}

function getTopLevelLine(yaml: string, key: string): string | undefined {
  return yaml.split("\n").find((line) => line.startsWith(`${key}:`));
}

function splitPath(path: string): [folder: string, file: string] {
  const index = path.lastIndexOf("/");
  return [path.slice(0, index), path.slice(index + 1)];
}

function getFileName(name: string): string {
  return name.toLowerCase().replace(/[^\p{L}\p{N}.]/gu, "_");
}
