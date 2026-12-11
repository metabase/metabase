import { useCallback, useEffect, useRef, useState } from "react";
import { useLatest, useMount } from "react-use";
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
  customName: string | undefined;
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
  const [isCleared, setIsCleared] = useState(false);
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
    setIsCleared(false);
  }, []);

  const run = useCallback(
    async (
      source: string,
      generated?: { suggestedName?: string },
    ): Promise<boolean> => {
      if (initialDraft == null) {
        return false;
      }
      // running the same formula again keeps the name that AI gave it
      const suggestedName =
        generated !== undefined
          ? generated.suggestedName
          : getSuggestedName(source, lastRun);
      const submission = ++submissionRef.current;
      const { error, expressionClause } = compile(source);
      if (error != null || expressionClause == null) {
        setError(error);
        return false;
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
        return false;
      }
      const customName = customNameRef.current;
      const draft = getExpressionDraftQuery(
        query,
        stageIndex,
        target,
        { clause: expressionClause, formula },
        initialDraft.hasCustomName,
        customName ?? suggestedName,
      );
      if (draft == null) {
        return false;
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
        customName,
        suggestedName,
        previewQuery,
      });
      if (previewQuery != null) {
        draftPreview?.show(previewQuery);
      }
      return true;
    },
    [compile, query, stageIndex, target, initialDraft, lastRun, draftPreview],
  );

  /**
   * Returns why the formula didn't run, or null. A formula that doesn't compile in this
   * step, or that AI made for a question that has changed since, leaves the draft as it is.
   */
  const runGenerated = useCallback(
    async (source: string, name?: string): Promise<string | null> => {
      const questionChangedMessage = t`The question changed while AI was answering. Try again.`;
      if (!isSameQuery(query, queryRef.current)) {
        return questionChangedMessage;
      }
      const { error } = compile(source);
      if (error !== null) {
        return t`The generated expression doesn't work here: ${error.message}`;
      }
      handleSourceChange(source);
      const hasRun = await run(source, {
        suggestedName: name?.trim() || undefined,
      });
      return hasRun ? null : questionChangedMessage;
    },
    [query, compile, handleSourceChange, run],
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
   * Empties the formula and closes the preview, so that an answer or a preview that is
   * still pending can't show it again.
   */
  const clear = useCallback(() => {
    submissionRef.current += 1;
    setSource("");
    setError(null);
    setLastRun(null);
    setIsCleared(true);
    draftPreview?.close();
  }, [draftPreview]);

  const shownSource = lastRun?.source ?? initialDraft?.source;
  const isRenamedAfterRun =
    lastRun !== null && customName !== lastRun.customName;
  // a cleared draft has nothing to preview, so the preview shows the applied column
  const isPreviewOutdated =
    initialDraft !== null &&
    !isCleared &&
    (source !== shownSource || isRenamedAfterRun);
  // the preview keeps one refresh while the formula changes, and it runs the latest one
  const runLatest = useLatest(() => run(source));
  const refreshPreview = useCallback(() => runLatest.current(), [runLatest]);
  useEffect(() => {
    draftPreview?.setDraftRefresh(isPreviewOutdated ? refreshPreview : null);
  }, [draftPreview, isPreviewOutdated, refreshPreview]);

  /**
   * Mod+Enter: Run a changed formula. Shows the last Run again while the query is the
   * one that it was compiled against, and runs the formula again after a query change or
   * a rename.
   */
  const submit = () => {
    const action = getAction(source, lastRun);
    const isLastRunCurrent =
      action === "done" &&
      lastRun != null &&
      !isRenamedAfterRun &&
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
    clear,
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
