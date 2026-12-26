import { useEffect, useMemo, useReducer, useRef } from "react";

import { isSameQuery } from "metabase/querying/common/utils/queries";
import type * as Lib from "metabase-lib";

import type { NotebookStep, NotebookStepDraftPreview } from "../../types";

type DraftQuery = {
  query: Lib.Query;
  baseQuery: Lib.Query;
  wasOpen: boolean;
};

type StepPreviewState = {
  isOpen: boolean;
  /**
   * A new run id makes the open preview show the step's query as it is now. A custom
   * column preview sends a request only when that query differs from the shown one.
   */
  runId: number;
  draft: DraftQuery | null;
  draftRefresh: (() => void) | null;
};

type StepPreviewAction =
  | { type: "open" }
  | { type: "hide" }
  | { type: "close" }
  | { type: "show"; query: Lib.Query; baseQuery: Lib.Query }
  | { type: "discard" }
  | { type: "commit" }
  | { type: "set-draft-refresh"; refresh: (() => void) | null };

const INITIAL_STATE: StepPreviewState = {
  isOpen: false,
  runId: 0,
  draft: null,
  draftRefresh: null,
};

function reducer(
  state: StepPreviewState,
  action: StepPreviewAction,
): StepPreviewState {
  switch (action.type) {
    case "open":
    case "hide": {
      // a discard keeps the visibility that the user chose last; a Run opens on its own
      const { draft } = state;
      const isOpen = action.type === "open";
      return {
        ...state,
        isOpen,
        draft: draft !== null ? { ...draft, wasOpen: isOpen } : null,
      };
    }
    case "close":
      return { ...state, isOpen: false, draft: null };
    case "show": {
      const { draft } = state;
      const isShownDraft =
        draft !== null &&
        isSameQuery(draft.baseQuery, action.baseQuery) &&
        isSameQuery(draft.query, action.query);
      if (isShownDraft) {
        return { ...state, isOpen: true, draftRefresh: null };
      }
      return {
        isOpen: true,
        runId: state.runId + 1,
        draft: {
          query: action.query,
          baseQuery: action.baseQuery,
          wasOpen: draft ? draft.wasOpen : state.isOpen,
        },
        draftRefresh: null,
      };
    }
    case "discard": {
      const { draft } = state;
      if (draft === null) {
        return { ...state, draftRefresh: null };
      }
      if (!draft.wasOpen) {
        return { ...state, isOpen: false, draft: null, draftRefresh: null };
      }
      // the open preview shows the draft's rows, so it loads the step's own query again
      return {
        isOpen: true,
        runId: state.isOpen ? state.runId + 1 : state.runId,
        draft: null,
        draftRefresh: null,
      };
    }
    case "commit":
      return { ...state, draft: null, draftRefresh: null };
    case "set-draft-refresh":
      return state.draftRefresh === action.refresh
        ? state
        : { ...state, draftRefresh: action.refresh };
  }
}

/**
 * The open state and the query of a step's preview, which can show a draft query that
 * the working question doesn't have yet.
 */
export function useStepPreview(step: NotebookStep) {
  const [state, dispatch] = useReducer(reducer, INITIAL_STATE);
  // read when a draft is shown, so that the draft preview stays the same object
  const stepQueryRef = useRef(step.query);
  useEffect(() => {
    stepQueryRef.current = step.query;
  }, [step.query]);

  const draftPreview = useMemo<NotebookStepDraftPreview>(
    () => ({
      show: (query) =>
        dispatch({ type: "show", query, baseQuery: stepQueryRef.current }),
      discard: () => dispatch({ type: "discard" }),
      commit: () => dispatch({ type: "commit" }),
      close: () => dispatch({ type: "close" }),
      setDraftRefresh: (refresh) =>
        dispatch({ type: "set-draft-refresh", refresh }),
    }),
    [],
  );

  const isDraftShown = useMemo(
    () => state.draft != null && isSameQuery(state.draft.baseQuery, step.query),
    [state.draft, step.query],
  );
  const previewQuery = isDraftShown ? state.draft?.query : step.previewQuery;

  return {
    isOpen: state.isOpen,
    runId: state.runId,
    previewQuery: previewQuery ?? null,
    draftRefresh: state.draftRefresh,
    draftPreview,
    open: () => dispatch({ type: "open" }),
    hide: () => dispatch({ type: "hide" }),
  };
}
