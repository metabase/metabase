import { Box } from "metabase/ui";

import { EditorFrame } from "./EditorFrame";
import S from "./FormulaDraftEditor.module.css";

/** An empty frame of the editor's size, so the host doesn't jump when the editor loads. */
export function EmptyEditorFrame() {
  return (
    <EditorFrame>
      <Box className={S.code} />
    </EditorFrame>
  );
}
