import { ReactNodeViewRenderer } from "@tiptap/react";

import {
  type DraftActionsOptions,
  type DraftSuggestionOptions,
  createDraftActions,
  createDraftKeysBeforeSuggestion,
  createDraftSuggestion,
  createEditorExtensions,
} from "../../editor";
import {
  ConnectorNodeView,
  PartNodeView,
  PillNodeView,
  RangeAndNodeView,
  ThenNodeView,
} from "../node-views";
import PartsS from "../pill/PartsCommon.module.css";

import S from "./FilterBar.module.css";

type ExtensionsOptions<F> = DraftActionsOptions<F> & {
  onSuggestionChange: DraftSuggestionOptions<F>["onChange"];
  onSuggestionKeyDown: DraftSuggestionOptions<F>["onKeyDown"];
};

const withDecorations = {
  update: ({ updateProps }: { updateProps: () => void }) => {
    updateProps();
    return true;
  },
};

export const createExtensions = <F,>({
  onSuggestionChange,
  onSuggestionKeyDown,
  ...options
}: ExtensionsOptions<F>) => {
  const actions = createDraftActions(options);

  return [
    ...createEditorExtensions({
      caretClassName: S.caret,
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
    }),
    createDraftKeysBeforeSuggestion(actions),
    createDraftSuggestion({
      actions,
      onChange: onSuggestionChange,
      onKeyDown: onSuggestionKeyDown,
    }),
  ];
};
