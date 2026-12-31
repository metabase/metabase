import { useMaybeLocation } from "metabase/router";

interface UseDocumentCommentUrlOptions {
  childTargetId?: string | null;
}

type CommentUrlLocation = { pathname: string; search: string };

/**
 * Document comments deep-link: `/comments/:childTargetId` path segment.
 * Empty outside a router.
 */
export function getDocumentCommentUrl(
  location: CommentUrlLocation | null,
  childTargetId: string | null | undefined,
) {
  if (!location?.pathname) {
    return "";
  }
  const { pathname, search } = location;
  const existingCommentIndex = pathname.lastIndexOf("/comments");
  const nextPathname =
    existingCommentIndex !== -1
      ? pathname.slice(0, existingCommentIndex)
      : pathname;
  return `${nextPathname}/comments${childTargetId ? `/${childTargetId}` : ""}${search}`;
}

/** {@link getDocumentCommentUrl} for the current location. */
export function useDocumentCommentUrl({
  childTargetId,
}: UseDocumentCommentUrlOptions) {
  return getDocumentCommentUrl(useMaybeLocation(), childTargetId);
}
