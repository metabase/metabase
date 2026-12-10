import { LRLanguage, LanguageSupport } from "@codemirror/language";
import { type Diagnostic, linter } from "@codemirror/lint";
import type { EditorView } from "@codemirror/view";

import {
  type ExpressionError,
  diagnoseAndCompile,
} from "metabase/querying/expressions";
import { parser } from "metabase/querying/expressions/tokenizer/parser";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { DEBOUNCE_VALIDATION_MS } from "./constants";
import { hasActiveSnippet } from "./utils";

const expressionLanguage = LRLanguage.define({
  parser,
  languageData: {},
});

type LintOptions = {
  expressionMode: Lib.ExpressionMode;
  query: Lib.Query;
  stageIndex: number;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  database: Pick<Database, "features"> | undefined;
};

const lint = (options: LintOptions) =>
  linter(
    (view: EditorView): Diagnostic[] => {
      if (hasActiveSnippet(view.state)) {
        return [];
      }

      const source = view.state.doc.toString();
      if (source === "") {
        return [];
      }
      const { error } = diagnoseAndCompile({ source, ...options });

      if (!error) {
        return [];
      }

      const position = getErrorPosition(error);

      return [
        {
          severity: "error",
          message: error.message,
          ...position,
        },
      ];
    },
    {
      delay: DEBOUNCE_VALIDATION_MS,
      tooltipFilter: () => [],
    },
  );

function getErrorPosition(error: ExpressionError | Error) {
  if ("pos" in error && "len" in error) {
    const pos = error.pos ?? 0;
    const len = error.len ?? 0;
    return {
      from: pos,
      to: pos + len,
    };
  }

  return {
    from: 0,
    to: 0,
  };
}

/**
 * The expression language. With `hasLinter: false`, typing never marks errors, and the
 * host shows them only when the user submits.
 */
export function customExpression({
  hasLinter = true,
  ...options
}: LintOptions & { hasLinter?: boolean }) {
  return new LanguageSupport(
    expressionLanguage,
    hasLinter ? [lint(options)] : [],
  );
}
