import type { Editor } from "@tiptap/core";
import { type Ref, useCallback, useState } from "react";
import _ from "underscore";

import {
  type ExtensionContext,
  type ValuePickerInfo,
  updateDraftValues,
} from "../../editor";
import type { FilterBarAdapter, KeyHandler } from "../../types";

export const useValuePicker = <F>(
  adapter: FilterBarAdapter<F>,
  popoverKeyHandlerRef: Ref<KeyHandler>,
) => {
  const [info, setInfo] = useState<ValuePickerInfo | null>(null);

  const update = useCallback(
    (next: ValuePickerInfo | null) =>
      setInfo((previous) => (_.isEqual(previous, next) ? previous : next)),
    [],
  );

  const render = (editor: Editor, context: ExtensionContext<F>) =>
    info &&
    adapter.stage(info.targetStage).renderValuePicker?.({
      parts: info.parts,
      query: info.query,
      inputIndex: info.inputIndex,
      keys: popoverKeyHandlerRef,
      onChange: ({ values, shouldCommit }) =>
        updateDraftValues(context, editor, values, shouldCommit),
    });

  return {
    update,
    render,
  };
};
