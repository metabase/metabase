import { getMetabaseRootPath } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";

const CONTENT_PATH = "/embed/permission-preview-content/";
const QUESTION_PATH_TYPES = ["question", "model", "metric"];
const ITEM_SLUG_PATTERN = /^(\d+)(?:-.*)?$/;

type PreviewItem = { type: "question"; id: number };

/** The path of the frame's page for an item (`question/12`), under the instance's subpath. */
export function getContentUrl(item: string) {
  return `${getMetabaseRootPath()}${CONTENT_PATH}${item}`;
}

export function isContentPath(pathname: string) {
  return pathname.startsWith(getContentUrl(""));
}

export function getItemFromContentPath(pathname: string) {
  return pathname.slice(getContentUrl("").length);
}

/**
 * The item a pasted link or path names (`question/12`), or `null` when it
 * names no question. Models and metrics open as questions.
 */
export function getItemFromLink(input: string) {
  const path = getPath(input.trim());
  const rootPath = getMetabaseRootPath();
  const pathInInstance = path?.startsWith(`${rootPath}/`)
    ? path.slice(rootPath.length)
    : path;
  const [type, slug] = pathInInstance?.split("/").filter(Boolean) ?? [];
  const id = slug?.match(ITEM_SLUG_PATTERN)?.[1];

  return id && QUESTION_PATH_TYPES.includes(type) ? `question/${id}` : null;
}

/** The address box's text for an item: the path a person sees in Metabase. */
export function getLinkText(item: string) {
  return `/${item}`;
}

function getPath(text: string) {
  try {
    return new URL(text, "http://metabase.invalid").pathname;
  } catch {
    return null;
  }
}

/** The question an item names, or `null` for anything else. */
export function parseItem(item: string): PreviewItem | null {
  const [type, id] = item.split("/");

  if (type === "question" && id && /^\d+$/.test(id)) {
    return { type, id: Number(id) };
  }
  return null;
}
