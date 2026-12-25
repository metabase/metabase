import type { Editor } from "@tiptap/react";
import { useCallback, useEffect, useRef } from "react";

import type { CardId } from "metabase-types/api";

import { insertCardEmbed } from "../utils/editorNodeUtils";

/**
 * PROTOTYPE: adds a chart to the document from outside of the editor: below the block with the
 * cursor, or at the end of a document that nobody clicked into yet.
 */
export function useInsertCardEmbed(editor: Editor | null) {
  const hasCursorRef = useRef(false);

  useEffect(() => {
    hasCursorRef.current = false;
    const handleFocus = () => {
      hasCursorRef.current = true;
    };
    editor?.on("focus", handleFocus);
    return () => {
      editor?.off("focus", handleFocus);
    };
  }, [editor]);

  return useCallback(
    (cardId: CardId) => {
      if (editor != null) {
        insertCardEmbed(editor, cardId, { isAtEnd: !hasCursorRef.current });
        // the new chart is selected now, and the next one goes below it
        hasCursorRef.current = true;
      }
    },
    [editor],
  );
}
