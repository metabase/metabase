import type { Range } from "@tiptap/core";
import type { ReactNode } from "react";

export type ExternalEditorView = { range: Range; content: ReactNode };
export type ValuePickerView = { content: ReactNode; ownsFocus: boolean };
