import type { Extension } from "@codemirror/state";
import { EditorView, tooltips } from "@codemirror/view";
import { useMemo } from "react";

import {
  type GetColumnValues,
  type OpenExpressionList,
  suggestions,
} from "metabase/querying/expressions";
import { isNotNull } from "metabase/utils/types";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import S from "./Editor.module.css";
import { customExpression } from "./language";

type Options = {
  expressionMode: Lib.ExpressionMode;
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  database: Pick<Database, "features"> | undefined;
  hasLinter?: boolean;
  hasCodeAssistance?: boolean;
  openExpressionList?: OpenExpressionList;
  getColumnValues?: GetColumnValues;
  extensions?: Extension[];
};

function getTooltipParent() {
  let el = document.getElementById("query-builder-tooltip-parent");
  if (el) {
    return el;
  }

  el = document.createElement("div");
  el.id = "query-builder-tooltip-parent";
  el.className = S.tooltips;
  document.body.append(el);
  return el;
}

export function useExtensions(options: Options): Extension[] {
  const {
    expressionMode,
    query,
    stageIndex,
    availableColumns,
    availableMetrics,
    database,
    hasLinter,
    hasCodeAssistance,
    openExpressionList,
    getColumnValues,
    extensions: extra = [],
  } = options;

  return useMemo(() => {
    return [
      customExpression({
        expressionMode,
        query,
        stageIndex,
        availableColumns,
        availableMetrics,
        database,
        hasLinter,
      }),
      expander(),
      suggestions({
        query,
        stageIndex,
        expressionMode,
        availableColumns,
        availableMetrics,
        database,
        hasCodeAssistance,
        openExpressionList,
        getColumnValues,
      }),
      tooltips({
        position: "fixed",
        parent: getTooltipParent(),
      }),
      ...extra,
    ]
      .flat()
      .filter(isNotNull);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [
    expressionMode,
    query,
    stageIndex,
    availableColumns,
    database,
    hasLinter,
    hasCodeAssistance,
    openExpressionList,
    getColumnValues,
    // eslint-disable-next-line react-hooks/exhaustive-deps
    ...extra,
  ]);
}

/**
 * Expands -> to → when the user is typing.
 */
function expander() {
  return EditorView.updateListener.of((update) => {
    if (!update.docChanged) {
      return;
    }
    const { state, view } = update;
    const pos = state.selection.main.head;
    const before = state.doc.sliceString(pos - 2, pos);

    if (before !== "->") {
      return;
    }

    view.dispatch({
      changes: {
        from: pos - 2,
        to: pos,
        insert: "→",
      },
    });
  });
}
