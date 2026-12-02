import { getMetabaseRootPath } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";

const PREVIEW_CONTENT_PATH = "/embed/permission-preview-content/";
const ITEM_SLUG_PATTERN = /^(\d+)(?:-.*)?$/;

/** What the frame shows for an item that names nothing it can open. */
export const NOT_FOUND_ITEM = "not-found";

/** The frame's start: every collection the person can reach. */
export const ALL_COLLECTIONS_ITEM = "collection/all";

type PreviewItem =
  | { type: "collection"; id: number | "root" | "all" }
  | { type: "dashboard"; id: number }
  | { type: "question"; id: number };

/** The path of the frame's page for an item (`question/12`), under the instance's subpath. */
export function getPreviewContentUrl(item: string) {
  return `${getMetabaseRootPath()}${PREVIEW_CONTENT_PATH}${item}`;
}

export function isPreviewContentPath(pathname: string) {
  return pathname.startsWith(getPreviewContentUrl(""));
}

export function getItemFromPreviewContentPath(pathname: string) {
  return pathname.slice(getPreviewContentUrl("").length);
}

/**
 * The item a pasted link or path names (`dashboard/12`), or `NOT_FOUND_ITEM`
 * when it names none. The root path is All collections; models and metrics
 * open as questions.
 */
export function getItemFromLink(input: string) {
  const text = input.trim();
  const path = text === "" ? null : getPath(text);
  if (path == null) {
    return NOT_FOUND_ITEM;
  }

  const rootPath = getMetabaseRootPath();
  const pathInInstance = path.startsWith(`${rootPath}/`)
    ? path.slice(rootPath.length)
    : path;
  const [type, slug] = pathInInstance.split("/").filter(Boolean);
  if (type === undefined) {
    return ALL_COLLECTIONS_ITEM;
  }

  const id = slug?.match(ITEM_SLUG_PATTERN)?.[1];
  if (type === "collection" && (slug === "root" || slug === "all")) {
    return `collection/${slug}`;
  }
  if (id && (type === "collection" || type === "dashboard")) {
    return `${type}/${id}`;
  }
  if (id && (type === "question" || type === "model" || type === "metric")) {
    return `question/${id}`;
  }
  return NOT_FOUND_ITEM;
}

/** The address box's text for an item: the path a person sees in Metabase. */
export function getLinkText(item: string) {
  return item === ALL_COLLECTIONS_ITEM ? "/" : `/${item}`;
}

function getPath(text: string) {
  try {
    return new URL(text, "http://metabase.invalid").pathname;
  } catch {
    return null;
  }
}

/** What an item names, or `null` for anything the frame can't open. */
export function parseItem(item: string): PreviewItem | null {
  const [type, id] = item.split("/");

  if (type === "collection" && (id === "root" || id === "all")) {
    return { type, id };
  }
  if (
    id &&
    /^\d+$/.test(id) &&
    (type === "collection" || type === "dashboard" || type === "question")
  ) {
    return { type, id: Number(id) };
  }
  return null;
}
