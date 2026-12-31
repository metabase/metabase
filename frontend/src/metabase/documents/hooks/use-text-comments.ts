import type { Editor } from "@tiptap/react";
import { useCallback, useEffect, useMemo } from "react";
import { useLatest } from "react-use";

import { useListCommentsQuery } from "metabase/api";
import { getUnresolvedComments } from "metabase/comments/hooks/use-unresolved-comments-count";
import {
  getCommentThreads,
  getListCommentsQuery,
} from "metabase/comments/utils";
import { useSelector } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { useMaybeLocation, useNavigate } from "metabase/router";
import { uuid } from "metabase/utils/uuid";
import type { Comment } from "metabase-types/api";

import {
  TextComment,
  setTextCommentHighlights,
} from "../components/editor-extensions/TextComment";

import { getDocumentCommentUrl } from "./use-document-comment-url";

function getUnresolvedChildTargetIds(comments: Comment[] | undefined) {
  const ids = new Set<string>();
  for (const comment of getUnresolvedComments(getCommentThreads(comments))) {
    if (comment.child_target_id != null) {
      ids.add(comment.child_target_id);
    }
  }
  return ids;
}

/**
 * Comments anchored to a text selection in the document editor: highlights
 * text that has unresolved comments, opens a thread when its text is clicked,
 * and handles the comment keyboard shortcut.
 *
 * Returns a function that starts a comment thread on the current selection,
 * or `undefined` when a thread can't be started: the host doesn't support text
 * comments, the document is read-only, or it hasn't been saved yet.
 */
export function useTextComments(
  editor: Editor,
  { editable }: { editable: boolean },
): (() => void) | undefined {
  const host = useEditorHost();
  const isEnabled = host.capabilities.canCommentOnText ?? false;
  const navigate = useNavigate();
  const locationRef = useLatest(useMaybeLocation());
  const document = useSelector(host.selectors.getCurrentDocument);
  const documentId = document?.id;
  const openId = useSelector(host.selectors.getChildTargetId);
  const hoveredId = useSelector(host.selectors.getHoveredChildTargetId);

  const { data: commentsData } = useListCommentsQuery(
    getListCommentsQuery(
      isEnabled && documentId != null
        ? { target_id: documentId, target_type: "document" }
        : undefined,
    ),
  );
  const unresolvedIds = useMemo(
    () => getUnresolvedChildTargetIds(commentsData?.comments),
    [commentsData],
  );

  useEffect(() => {
    if (!isEnabled || editor.isDestroyed) {
      return;
    }
    const ids = new Set(unresolvedIds);
    // The open thread stays highlighted while its first comment is written.
    for (const id of [openId, hoveredId]) {
      if (id != null) {
        ids.add(id);
      }
    }
    setTextCommentHighlights(editor, { ids, activeId: hoveredId ?? openId });
  }, [editor, isEnabled, unresolvedIds, openId, hoveredId]);

  const openComment = useCallback(
    (childTargetId: string) => {
      navigate(getDocumentCommentUrl(locationRef.current, childTargetId));
    },
    [navigate, locationRef],
  );

  const addComment = useCallback(() => {
    const { from, to, empty } = editor.state.selection;
    if (empty) {
      return;
    }
    const type = editor.schema.marks[TextComment.name];
    const id = uuid();
    editor
      .chain()
      .command(({ tr }) => {
        tr.addMark(from, to, type.create({ id }));
        return true;
      })
      // Collapsing the selection dismisses the formatting menu.
      .setTextSelection(to)
      .run();
    // Inline code accepts no other marks, so a selection of nothing but code
    // has no text to anchor the thread to.
    if (editor.state.doc.rangeHasMark(from, to, type)) {
      openComment(id);
    }
  }, [editor, openComment]);

  const canAddComment = isEnabled && editable && documentId != null;

  useEffect(() => {
    if (!isEnabled) {
      return;
    }
    editor.on("openTextComment", openComment);
    return () => {
      editor.off("openTextComment", openComment);
    };
  }, [editor, isEnabled, openComment]);

  useEffect(() => {
    if (!canAddComment) {
      return;
    }
    editor.on("addTextComment", addComment);
    return () => {
      editor.off("addTextComment", addComment);
    };
  }, [editor, canAddComment, addComment]);

  return canAddComment ? addComment : undefined;
}
