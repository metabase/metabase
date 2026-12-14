import type { ReactNode } from "react";

export type ExternalEditorView = { pos: number; content: ReactNode };
export type ValuePickerView = { content: ReactNode; ownsFocus: boolean };
