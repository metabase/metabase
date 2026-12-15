import { type Editor, Extension } from "@tiptap/core";

import { checkNotNull } from "metabase/utils/types";

import type { EditorContext } from "../context";

const NAME = "filterBarEditorContext";

type ContextStorage = { context: unknown };

declare module "@tiptap/core" {
  interface Storage {
    [NAME]: ContextStorage;
  }
}

/** Makes EditorContext accessible from Editor via getContext */
export const createEditorContext = <F>(context: EditorContext<F>) =>
  Extension.create<Record<string, never>, ContextStorage>({
    name: NAME,
    addStorage: () => ({ context }),
  });

/** Returns the EditorContext associated with `editor` */
export const getContext = <F = unknown>(editor: Editor): EditorContext<F> =>
  // editor storage is necessarily non-generic, hence cast is needed
  checkNotNull(editor.storage[NAME].context) as EditorContext<F>;
