import { useCallback, useEffect, useRef, useState } from "react";
import { useLatest, useMount } from "react-use";
import { t } from "ttag";

import { isSameQuery } from "metabase/querying/common/utils/queries";
import {
  type ExpressionError,
  diagnoseAndCompile,
  format,
  isExpressionError,
} from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import {
  type CustomExpressionLocation,
  trackExpressionApplied,
} from "./analytics";
import { useExpressionOrigin } from "./use-expression-origin";

/** The editor shows the formula on lines of this width, as the base editor does. */
const DISPLAY_PRINT_WIDTH = 55;

export type FormulaDraftAction = "cancel" | "run" | "done";

export type FormulaDraft = {
  clause: Lib.ExpressionClause;
  /** The formula on one line. The default column name comes from it. */
  formula: string;
  suggestedName?: string;
};

export type FormulaDraftQuery = {
  query: Lib.Query;
  name?: string;
};

/** Shows a query that the working question doesn't have yet in the preview of the step. */
export type FormulaDraftPreview = {
  show: (query: Lib.Query) => void;
  discard: () => void;
  close: () => void;
  setDraftRefresh: (refresh: (() => void) | null) => void;
};

type InitialDraft = { source: string; formula: string };

type DraftRun = {
  baseQuery: Lib.Query;
  source: string;
  formula: string;
  name: string | undefined;
  customName?: string;
  suggestedName?: string;
  previewQuery: Lib.Query | null;
};

type UseFormulaDraftOptions = {
  location: CustomExpressionLocation;
  query: Lib.Query;
  stageIndex: number;
  expressionMode: Lib.ExpressionMode;
  expressionIndex?: number;
  initialClause: Lib.Expressionable | undefined;
  customName?: string;
  availableColumns: Lib.ColumnMetadata[];
  availableMetrics?: Lib.MetricMetadata[];
  database: Pick<Database, "features"> | undefined;
  /**
   * The query with the draft in place of the edited clause, or `undefined` when that
   * clause is gone. An error keeps the draft open and shows why it can't apply.
   * `initialFormula` is the formula of the edited clause.
   */
  getDraftQuery: (
    query: Lib.Query,
    draft: FormulaDraft,
    initialFormula: string | undefined,
  ) => FormulaDraftQuery | ExpressionError | undefined;
  /**
   * Without a Run step, Done checks the formula against the current query and applies
   * it, so the action is Done for any non-empty text. Mod+Enter only checks the formula
   * and formats it.
   */
  hasRunStep?: boolean;
  preview?: {
    draftPreview: FormulaDraftPreview;
    clauseType: Lib.ClauseType;
  };
  /** Resolves to `false` when the host drops the draft. The editor still closes. */
  onApply: (
    draft: FormulaDraft,
    draftQuery: FormulaDraftQuery,
  ) => Promise<boolean | void> | void;
  onClose: () => void;
};

/**
 * The formula that the user edits, and its Done step. With the default Run step, Run
 * checks the formula and shows it in the step preview. Only Done applies it, once. A
 * Done that closes the editor also closes the step preview.
 */
export function useFormulaDraft({
  location,
  query,
  stageIndex,
  expressionMode,
  expressionIndex,
  initialClause,
  customName,
  availableColumns,
  availableMetrics,
  database,
  getDraftQuery,
  hasRunStep = true,
  preview,
  onApply,
  onClose,
}: UseFormulaDraftOptions) {
  // kept from the first render, because `initialClause` goes away when the query loses it
  const [isNewClause] = useState(initialClause === undefined);
  const [initialDraft, setInitialDraft] = useState<InitialDraft | null>(
    initialClause == null ? { source: "", formula: "" } : null,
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
  const draftPreview = preview?.draftPreview;
  const { originExtension, startFromAi, setFormatted, getOrigin } =
    useExpressionOrigin();
  // a name that the user gives while AI answers applies to that answer
  const getDraftQueryRef = useRef(getDraftQuery);
  useEffect(() => {
    getDraftQueryRef.current = getDraftQuery;
  }, [getDraftQuery]);

  useMount(() => {
    if (initialClause == null) {
      return;
    }
    const submission = submissionRef.current;
    formatClause(initialClause, query, stageIndex).then(
      ([display, formula]) => {
        if (submission !== submissionRef.current) {
          return;
        }
        setInitialDraft({ source: display, formula });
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
        expressionMode,
        query,
        stageIndex,
        expressionIndex,
        availableColumns,
        availableMetrics,
        database,
      }),
    [
      expressionMode,
      query,
      stageIndex,
      expressionIndex,
      availableColumns,
      availableMetrics,
      database,
    ],
  );

  /** The formula as Run shows it, or null when it doesn't compile in this step. */
  const formatIfValid = useCallback(
    async (source: string) => {
      const result = compile(source);
      if (result.error !== null) {
        return null;
      }
      const [display] = await formatClause(
        result.expressionClause,
        query,
        stageIndex,
        source,
      );
      return display;
    },
    [compile, query, stageIndex],
  );

  const handleSourceChange = useCallback((source: string) => {
    submissionRef.current += 1;
    setSource(source);
    setError(null);
    setIsCleared(false);
  }, []);

  /**
   * Checks and formats the text. Returns the draft run, the error of a formula that
   * doesn't compile, or `null` when the run is stale or its clause is gone.
   */
  const check = useCallback(
    async (
      source: string,
      generated?: { suggestedName?: string },
    ): Promise<DraftRun | ExpressionError | null> => {
      if (initialDraft == null) {
        return null;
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
        return error;
      }

      const [display, formula] = await formatClause(
        expressionClause,
        query,
        stageIndex,
        source,
      );
      setFormatted(source, formula);
      const isStale =
        submission !== submissionRef.current ||
        !isSameQuery(query, queryRef.current);
      if (isStale) {
        return null;
      }
      const draft = getDraftQueryRef.current(
        query,
        { clause: expressionClause, formula, suggestedName },
        initialDraft.formula,
      );
      if (draft == null) {
        return null;
      }
      if (isExpressionError(draft)) {
        setError(draft);
        return draft;
      }

      const previewQuery =
        preview != null
          ? Lib.previewQuery(draft.query, stageIndex, preview.clauseType, null)
          : null;
      const run: DraftRun = {
        baseQuery: query,
        source: display,
        formula,
        name: draft.name,
        customName,
        suggestedName,
        previewQuery,
      };
      setSource(display);
      setError(null);
      setLastRun(run);
      return run;
    },
    [
      compile,
      query,
      stageIndex,
      initialDraft,
      lastRun,
      customName,
      preview,
      setFormatted,
    ],
  );

  const run = useCallback(
    async (source: string, generated?: { suggestedName?: string }) => {
      const result = await check(source, generated);
      if (result && !isExpressionError(result) && result.previewQuery) {
        draftPreview?.show(result.previewQuery);
      }
      return result;
    },
    [check, draftPreview],
  );

  /** A generated formula that compiles stays editable even if the host rejects the preview. */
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
      startFromAi(source);
      const result = await run(source, {
        suggestedName: name?.trim() || undefined,
      });
      if (result === null) {
        return questionChangedMessage;
      }
      return isExpressionError(result) ? result.message : null;
    },
    [query, compile, handleSourceChange, startFromAi, run],
  );

  const isDirty = initialDraft !== null && source !== initialDraft.source;
  const isUnchangedClause =
    initialClause !== undefined && initialDraft !== null && !isDirty;

  /** Resolves to the error that stops Done when the formula doesn't compile, or to null. */
  const apply = useCallback(async (): Promise<ExpressionError | null> => {
    if (isApplying || initialDraft == null) {
      return null;
    }
    if (isUnchangedClause) {
      draftPreview?.close();
      onClose();
      return null;
    }

    const checkedRun = hasRunStep
      ? getCurrentRun(source, lastRun)
      : await check(source);
    if (checkedRun === null || isExpressionError(checkedRun)) {
      return checkedRun;
    }
    // the query can change after Run, so the formula is checked again against it
    const { error, expressionClause } = compile(checkedRun.source);
    if (error != null || expressionClause == null) {
      setError(error);
      return error;
    }
    const draft = {
      clause: expressionClause,
      formula: checkedRun.formula,
      suggestedName: checkedRun.suggestedName,
    };
    const draftQuery = getDraftQuery(query, draft, initialDraft.formula);
    if (draftQuery == null) {
      onClose();
      return null;
    }
    if (isExpressionError(draftQuery)) {
      setError(draftQuery);
      return draftQuery;
    }

    setIsApplying(true);
    try {
      const isApplied = (await onApply(draft, draftQuery)) !== false;
      const isChanged = isNewClause || draft.formula !== initialDraft.formula;
      if (isApplied && isChanged) {
        trackExpressionApplied(location, getOrigin(draft.formula));
      }
      draftPreview?.close();
      onClose();
    } catch {
      // the draft stays open, so the user can try again
    } finally {
      setIsApplying(false);
    }
    return null;
  }, [
    isApplying,
    initialDraft,
    isUnchangedClause,
    source,
    hasRunStep,
    lastRun,
    check,
    compile,
    getDraftQuery,
    query,
    onApply,
    isNewClause,
    location,
    getOrigin,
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
  const isQueryChangedAfterRun =
    lastRun !== null && !isSameQuery(lastRun.baseQuery, query);
  // a cleared draft has nothing to preview, so the preview shows the applied clause
  const isPreviewOutdated =
    initialDraft !== null &&
    !isCleared &&
    (source !== shownSource || isRenamedAfterRun || isQueryChangedAfterRun);
  // the preview keeps one refresh while the formula changes, and it runs the latest one
  const runLatest = useLatest(() => run(source));
  const refreshPreview = useCallback(() => runLatest.current(), [runLatest]);
  useEffect(() => {
    draftPreview?.setDraftRefresh(isPreviewOutdated ? refreshPreview : null);
  }, [draftPreview, isPreviewOutdated, refreshPreview]);

  const shortcutAction = getAction(source, lastRun, hasRunStep);
  // Done closes an unchanged clause, while Mod+Enter still previews it from the code or
  // from an empty Ask AI prompt
  const action =
    shortcutAction === "run" && isUnchangedClause ? "done" : shortcutAction;

  /**
   * Mod+Enter: Run the formula, also an unchanged one. Shows the last Run again while the
   * query is the one that it was compiled against, and runs the formula again after a
   * query change or a rename.
   *
   * Without a Run step, Mod+Enter only checks and formats the formula.
   */
  const submit = () => {
    const isLastRunCurrent =
      source === lastRun?.source &&
      !isRenamedAfterRun &&
      isSameQuery(lastRun.baseQuery, query);
    if (isLastRunCurrent) {
      if (lastRun.previewQuery != null) {
        draftPreview?.show(lastRun.previewQuery);
      }
    } else if (shortcutAction !== "cancel") {
      run(source);
    }
  };

  return {
    location,
    originExtension,
    isNewClause,
    isLoading: initialDraft == null,
    isDirty,
    isApplying,
    source,
    error,
    action,
    shortcutAction,
    draftName: lastRun?.name,
    onSourceChange: handleSourceChange,
    compile,
    formatIfValid,
    run: () => run(source),
    runGenerated,
    clear,
    apply,
    submit,
  };
}

export type FormulaDraftState = ReturnType<typeof useFormulaDraft>;

function getSuggestedName(source: string, lastRun: DraftRun | null) {
  return source === lastRun?.source ? lastRun.suggestedName : undefined;
}

function getCurrentRun(source: string, lastRun: DraftRun | null) {
  return lastRun?.source === source ? lastRun : null;
}

/** The `getDraftQuery` of a host without a Run step that applies the clause itself in `onApply`. */
export function getUnchangedQuery(query: Lib.Query): FormulaDraftQuery {
  return { query };
}

function getAction(
  source: string,
  lastRun: DraftRun | null,
  hasRunStep: boolean,
): FormulaDraftAction {
  if (source.trim() === "") {
    return "cancel";
  }
  if (!hasRunStep || source === lastRun?.source) {
    return "done";
  }
  return "run";
}

/** Returns the formula as the editor shows it, and on one line for the column name. */
async function formatClause(
  clause: Lib.Expressionable,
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
