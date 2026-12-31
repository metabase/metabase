import type { Editor } from "@tiptap/react";

import { EditorBubbleMenu } from "metabase/rich_text_editing/tiptap/components/EditorBubbleMenu/EditorBubbleMenu";

import { useTextComments } from "../../hooks/use-text-comments";

interface DocumentBubbleMenuProps {
  editor: Editor;
  editable: boolean;
  disallowedNodes: string[];
  disallowedFullySelectedNodes: string[];
}

/**
 * The document's selection menu: formatting plus, where text comments are
 * available, a Comment button. Renders no menu for a read-only document, but
 * stays mounted so commented text is still highlighted and opens its thread.
 */
export const DocumentBubbleMenu = ({
  editor,
  editable,
  disallowedNodes,
  disallowedFullySelectedNodes,
}: DocumentBubbleMenuProps) => {
  const addComment = useTextComments(editor, { editable });

  if (!editable) {
    return null;
  }

  return (
    <EditorBubbleMenu
      editor={editor}
      disallowedNodes={disallowedNodes}
      disallowedFullySelectedNodes={disallowedFullySelectedNodes}
      onComment={addComment}
    />
  );
};
