import type { ReactNode } from "react";

export type ExternalEditorView = {
  content: ReactNode;
  isDetached: boolean;
};
export type ValuePickerView = { content: ReactNode; ownsFocus: boolean };
