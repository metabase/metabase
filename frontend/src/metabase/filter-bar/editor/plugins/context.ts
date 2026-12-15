import { type Editor, Extension } from "@tiptap/core";

import { checkNotNull } from "metabase/utils/types";

import type { ExtensionContext } from "../extensions";

const NAME = "filterBarExtensionContext";

type ContextStorage = { context: unknown };

declare module "@tiptap/core" {
  interface Storage {
    [NAME]: ContextStorage;
  }
}

/** Makes ExtensionContext accessible from Editor via getExtensionContext */
export const createContext = <F>(context: ExtensionContext<F>) =>
  Extension.create<Record<string, never>, ContextStorage>({
    name: NAME,
    addStorage: () => ({ context }),
  });

export const getExtensionContext = <F = unknown>(
  editor: Editor,
): ExtensionContext<F> =>
  // editor storage is necessarily non-generic, hence cast is needed
  checkNotNull(editor.storage[NAME].context) as ExtensionContext<F>;
