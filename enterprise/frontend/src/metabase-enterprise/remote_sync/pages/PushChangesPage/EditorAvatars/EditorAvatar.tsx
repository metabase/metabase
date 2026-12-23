import { useContext } from "react";

import { UserAvatar } from "metabase/common/components/UserAvatar";
import type { RemoteSyncEditor } from "metabase-types/api";

import { EditorColorsContext } from "./editor-colors";

type EditorAvatarProps = {
  editor: RemoteSyncEditor;
  className?: string;
};

/** The avatar of a person in the color that `EditorColorsContext` has for them. */
export function EditorAvatar({ editor, className }: EditorAvatarProps) {
  const colors = useContext(EditorColorsContext);

  return (
    <UserAvatar
      user={editor}
      bg={colors.get(editor.id)}
      className={className}
    />
  );
}
