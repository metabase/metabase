import { useCallback, useEffect, useRef, useState } from "react";
import { useMount } from "react-use";
import { t } from "ttag";

import {
  type ExpressionError,
  diagnoseAndCompile,
  format,
} from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import { isDefaultFormulaName } from "../../../../components/FormulaEditor";
import type { NotebookStepDraftPreview } from "../../../types";
import { isSameQuery } from "../../../utils/queries";
import type { NotebookEditorTarget } from "../../NotebookEditorProvider";
import { getExpressionDraftQuery } from "../utils";

/** The editor shows the formula on lines of this width, as the base editor does. */
const DISPLAY_PRINT_WIDTH = 55;

export type ExpressionDraftAction = "cancel" | "run" | "done";

type InitialDraft = { source: string; hasCustomName: boolean };

type DraftRun = {
  baseQuery: Lib.Query;
  source: string;
  formula: string;
  name: string;
  /** The name that AI gave the formula, which a new column takes unless the user named it. */
  suggestedName?: string;
  previewQuery: Lib.Query | null;
};

type UseExpressionDraftOptions = {
  query: Lib.Query;
  stageIndex: number;
  target: NotebookEditorTarget;
  customName: string | undefined;
  expressionIndex: number | undefined;
  availableColumns: Lib.ColumnMetadata[];
  database: Pick<Database, "features"> | undefined;
  draftPreview: NotebookStepDraftPreview | undefined;
  updateQuery: (query: Lib.Query) => Promise<void>;
  onClose: () => void;
};

/**
 * The formula that the user edits, and its Run and Done steps. Run shows the formula in
 * the step preview. Only Done changes the query.
 */
export function useExpressionDraft({
  query,
  stageIndex,
  target,
  customName,
  expressionIndex,
  availableColumns,
  database,
  draftPreview,
  updateQuery,
  onClose,
}: UseExpressionDraftOptions) {
  const [initialDraft, setInitialDraft] = useState<InitialDraft | null>(
    target.type === "new" ? { source: "", hasCustomName: false } : null,
  );
  const [source, setSource] = useState("");
  const [lastRun, setLastRun] = useState<DraftRun | null>(null);
  const [error, setError] = useState<ExpressionError | null>(null);
  const [isApplying, setIsApplying] = useState(false);
  // a Run result applies only while its submission is the latest one
  const submissionRef = useRef(0);
  // a Run that formats while the query changes ends without a result
  const queryRef = useRef(query);
  useEffect(() => {
    queryRef.current = query;
  }, [query]);
  // a name that the user gives while AI answers applies to that answer
  const customNameRef = useRef(customName);
  useEffect(() => {
    customNameRef.current = customName;
  }, [customName]);

  useMount(() => {
    if (target.type !== "edit") {
      return;
    }
    const submission = submissionRef.current;
    formatClause(target.clause, query, stageIndex).then(
      ([display, formula]) => {
        if (submission !== submissionRef.current) {
          return;
        }
        const { displayName } = Lib.displayInfo(
          query,
          stageIndex,
          target.clause,
        );
        setInitialDraft({
          source: display,
          hasCustomName: !isDefaultFormulaName(displayName, formula),
        });
        setSource(display);
      },
    );
  });

  useEffect(() => {
    return () => {
      submissionRef.current += 1;
      draftPreview?.discard();
    };
  }, [draftPreview]);

  const compile = useCallback(
    (source: string) =>
      diagnoseAndCompile({
        source,
        expressionMode: "expression",
        query,
        stageIndex,
        expressionIndex,
        availableColumns,
        database,
      }),
    [query, stageIndex, expressionIndex, availableColumns, database],
  );

  const handleSourceChange = useCallback((source: string) => {
    submissionRef.current += 1;
    setSource(source);
    setError(null);
  }, []);

  const run = useCallback(
    async (source: string, generated?: { suggestedName?: string }) => {
      if (initialDraft == null) {
        return;
      }
      // running the same formula again keeps the name that AI gave it
      const suggestedName =
        generated != null
          ? generated.suggestedName
          : getSuggestedName(source, lastRun);
      const submission = ++submissionRef.current;
      const { error, expressionClause } = compile(source);
      if (error != null || expressionClause == null) {
        setError(error);
        return;
      }

      const [display, formula] = await formatClause(
        expressionClause,
        query,
        stageIndex,
        source,
      );
      const isStale =
        submission !== submissionRef.current ||
        !isSameQuery(query, queryRef.current);
      if (isStale) {
        return;
      }
      const draft = getExpressionDraftQuery(
        query,
        stageIndex,
        target,
        { clause: expressionClause, formula },
        initialDraft.hasCustomName,
        customNameRef.current ?? suggestedName,
      );
      if (draft == null) {
        return;
      }

      const previewQuery = Lib.previewQuery(
        draft.query,
        stageIndex,
        "expressions",
        null,
      );
      setSource(display);
      setLastRun({
        baseQuery: query,
        source: display,
        formula,
        name: draft.name,
        suggestedName,
        previewQuery,
      });
      if (previewQuery != null) {
        draftPreview?.show(previewQuery);
      }
    },
    [compile, query, stageIndex, target, initialDraft, lastRun, draftPreview],
  );

  /**
   * Puts a formula that AI generated in the draft and runs it, with the name that AI gave
   * it. A formula that doesn't compile in this step leaves the draft as it is, and its
   * error is returned.
   */
  const runGenerated = useCallback(
    async (source: string, name?: string): Promise<string | null> => {
      const { error, expressionClause } = compile(source);
      if (error != null || expressionClause == null) {
        return error?.message ?? t`Invalid expression`;
      }
      const suggestedName = name?.trim() || undefined;
      handleSourceChange(source);
      await run(source, { suggestedName });
      return null;
    },
    [compile, handleSourceChange, run],
  );

  const apply = useCallback(async () => {
    if (isApplying || lastRun == null || initialDraft == null) {
      return;
    }
    const isUnchanged =
      target.type === "edit" && lastRun.source === initialDraft.source;
    if (isUnchanged) {
      draftPreview?.commit();
      onClose();
      return;
    }

    // the query can change after Run, so the formula is checked again against it
    const { error, expressionClause } = compile(lastRun.source);
    if (error != null || expressionClause == null) {
      setError(error);
      return;
    }
    const draft = getExpressionDraftQuery(
      query,
      stageIndex,
      target,
      { clause: expressionClause, formula: lastRun.formula },
      initialDraft.hasCustomName,
      customName ?? lastRun.suggestedName,
    );
    if (draft == null) {
      onClose();
      return;
    }

    setIsApplying(true);
    try {
      await updateQuery(draft.query);
      draftPreview?.commit();
      onClose();
    } catch {
      // the draft stays open, so the user can try again
    } finally {
      setIsApplying(false);
    }
  }, [
    isApplying,
    lastRun,
    initialDraft,
    target,
    customName,
    compile,
    query,
    stageIndex,
    updateQuery,
    draftPreview,
    onClose,
  ]);

  /**
   * Mod+Enter: Run a changed formula. Shows the last Run again while the query is the
   * one that it was compiled against, and runs the formula again after a query change.
   */
  const submit = () => {
    const action = getAction(source, lastRun);
    const isLastRunCurrent =
      action === "done" &&
      lastRun != null &&
      isSameQuery(lastRun.baseQuery, query);
    if (isLastRunCurrent) {
      if (lastRun.previewQuery != null) {
        draftPreview?.show(lastRun.previewQuery);
      }
    } else if (action !== "cancel") {
      run(source);
    }
  };

  return {
    isLoading: initialDraft == null,
    isDirty:
      initialDraft != null &&
      (source !== initialDraft.source || customName !== undefined),
    isApplying,
    source,
    error,
    action: getAction(source, lastRun),
    draftName: lastRun?.name,
    onSourceChange: handleSourceChange,
    run: () => run(source),
    runGenerated,
    apply,
    submit,
  };
}

function getSuggestedName(source: string, lastRun: DraftRun | null) {
  return source === lastRun?.source ? lastRun.suggestedName : undefined;
}

function getAction(
  source: string,
  lastRun: DraftRun | null,
): ExpressionDraftAction {
  if (source.trim() === "") {
    return "cancel";
  }
  if (source === lastRun?.source) {
    return "done";
  }
  return "run";
}

/** Returns the formula as the editor shows it, and on one line for the column name. */
async function formatClause(
  clause: Lib.ExpressionClause,
  query: Lib.Query,
  stageIndex: number,
  fallback = "",
): Promise<[string, string]> {
  try {
    return await Promise.all([
      format(clause, { query, stageIndex, printWidth: DISPLAY_PRINT_WIDTH }),
      format(clause, { query, stageIndex, printWidth: Infinity }),
    ]);
  } catch {
    return [fallback, fallback.replace(/\s+/g, " ").trim()];
  }
}
