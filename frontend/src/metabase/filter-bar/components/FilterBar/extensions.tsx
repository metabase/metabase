import { ReactNodeViewRenderer } from "@tiptap/react";

import { type EditorContext, createEditorExtensions } from "../../editor";
import {
  ConnectorNodeView,
  PartNodeView,
  PillNodeView,
  RangeAndNodeView,
  ThenNodeView,
} from "../node-views";
import PartsS from "../pill/PartsCommon.module.css";

import S from "./FilterBar.module.css";

const withDecorations = {
  update: ({ updateProps }: { updateProps: () => void }) => {
    updateProps();
    return true;
  },
};

export const createExtensions = <F,>(context: EditorContext<F>) =>
  createEditorExtensions({
    caretClassName: S.caret,
    promptClassName: S.prompt,
    inputClassName: PartsS.input,
    nodeViews: {
      pill: ReactNodeViewRenderer(PillNodeView, withDecorations),
      connector: ReactNodeViewRenderer(ConnectorNodeView, withDecorations),
      then: ReactNodeViewRenderer(ThenNodeView),
      draft: ReactNodeViewRenderer(PillNodeView),
      column: ReactNodeViewRenderer(PartNodeView),
      operator: ReactNodeViewRenderer(PartNodeView),
      value: ReactNodeViewRenderer(PartNodeView),
      rangeAnd: ReactNodeViewRenderer(RangeAndNodeView),
    },
    context,
  });
