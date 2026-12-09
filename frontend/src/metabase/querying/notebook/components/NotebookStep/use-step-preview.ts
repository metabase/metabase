import { useEffect, useMemo, useReducer, useRef } from "react";

import type * as Lib from "metabase-lib";

import type { NotebookStep, NotebookStepDraftPreview } from "../../types";
import { isSameQuery } from "../../utils/queries";

type DraftQuery = {
  query: Lib.Query;
  /** The step's query when the draft was shown. Another change to the step ends the draft. */
  baseQuery: Lib.Query;
  wasOpen: boolean;
};

type StepPreviewState = {
  isOpen: boolean;
  /** A new key remounts the preview, which then loads its query again. */
  key: number;
  draft: DraftQuery | null;
};

type StepPreviewAction =
  | { type: "open" }
  | { type: "close" }
  | { type: "show"; query: Lib.Query; baseQuery: Lib.Query }
  | { type: "discard" }
  | { type: "commit" };

const INITIAL_STATE: StepPreviewState = { isOpen: false, key: 0, draft: null };

function reducer(
  state: StepPreviewState,
  action: StepPreviewAction,
): StepPreviewState {
  switch (action.type) {
    case "open":
      return { ...state, isOpen: true };
    case "close":
      return { ...state, isOpen: false, draft: null };
    case "show": {
      const { draft } = state;
      if (draft?.query === action.query) {
        return { ...state, isOpen: true };
      }
      return {
        isOpen: true,
        key: state.key + 1,
        draft: {
          query: action.query,
          baseQuery: action.baseQuery,
          wasOpen: draft ? draft.wasOpen : state.isOpen,
        },
      };
    }
    case "discard": {
      const { draft } = state;
      if (draft == null) {
        return state;
      }
      if (!draft.wasOpen) {
        return { ...state, isOpen: false, draft: null };
      }
      // the open preview shows the draft's rows, so it loads the step's own query again
      return {
        isOpen: true,
        key: state.isOpen ? state.key + 1 : state.key,
        draft: null,
      };
    }
    case "commit":
      return { ...state, draft: null };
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
    key: state.key,
    previewQuery: previewQuery ?? null,
    draftPreview,
    open: () => dispatch({ type: "open" }),
    close: () => dispatch({ type: "close" }),
  };
}
