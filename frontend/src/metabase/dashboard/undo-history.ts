import type { UnknownAction } from "@reduxjs/toolkit";
import _ from "underscore";

import type { Dispatch, GetState } from "metabase/redux/store";
import type {
  DashboardState,
  StoreDashboard,
  StoreDashcard,
} from "metabase/redux/store/dashboard";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type { DashCardId } from "metabase-types/api";

import { fetchCardData } from "./actions/data-fetching";
import { SIDEBAR_NAME } from "./constants";

/**
 * PROTOTYPE (Version B and later): undo and redo of the changes to the dashboard that is edited.
 * Each step keeps the whole dashboard and its cards as they were. Changes that come quickly one
 * after another (a drag and its copy, the steps of one notebook change) are one step.
 */

const UNDO = "metabase/dashboard/UNDO_DASHBOARD_EDIT";
const REDO = "metabase/dashboard/REDO_DASHBOARD_EDIT";

// Changes closer together than this are one step
const STEP_GAP_MS = 400;
const MAX_STEPS = 100;

type Snapshot = {
  dashboard: StoreDashboard;
  dashcards: Record<DashCardId, StoreDashcard>;
};

// Kept out of the store: the history is only for the edit session in this browser tab
const history: { past: Snapshot[]; future: Snapshot[]; lastChangeAt: number } =
  {
    past: [],
    future: [],
    lastChangeAt: 0,
  };

function clearHistory() {
  history.past = [];
  history.future = [];
  history.lastChangeAt = 0;
}

function takeSnapshot(state: DashboardState): Snapshot | null {
  const id = state.dashboardId;
  const dashboard = id == null ? null : state.dashboards[id];
  return dashboard == null ? null : { dashboard, dashcards: state.dashcards };
}

// What the person changed: not the marks that the app puts on new cards after they show
const getContent = (snapshot: Snapshot) => ({
  dashboard: snapshot.dashboard,
  dashcards: snapshot.dashboard.dashcards.map((id) =>
    _.omit(snapshot.dashcards[id] ?? {}, "justAdded"),
  ),
});

function isSameContent(before: Snapshot, after: Snapshot) {
  return (
    (before.dashboard === after.dashboard &&
      before.dashcards === after.dashcards) ||
    _.isEqual(getContent(before), getContent(after))
  );
}

function restore(state: DashboardState, snapshot: Snapshot): DashboardState {
  const { dashboard, dashcards } = snapshot;
  const tabIds = dashboard.tabs?.map((tab) => tab.id) ?? [];
  const selectedTabId =
    state.selectedTabId != null && !tabIds.includes(state.selectedTabId)
      ? (tabIds[0] ?? null)
      : state.selectedTabId;
  const { sidebar } = state;
  const sidebarDashcardId: unknown = sidebar.props.dashcardId;
  const sidebarDashcard =
    sidebar.name === SIDEBAR_NAME.cardQuery &&
    typeof sidebarDashcardId === "number"
      ? dashcards[sidebarDashcardId]
      : undefined;
  // the card's side panel closes when its card is gone
  const isSidebarCardGone =
    sidebar.name === SIDEBAR_NAME.cardQuery &&
    (sidebarDashcard == null || sidebarDashcard.isRemoved === true);
  return {
    ...state,
    dashboards: { ...state.dashboards, [dashboard.id]: dashboard },
    dashcards,
    selectedTabId,
    sidebar: isSidebarCardGone ? { props: {} } : sidebar,
  };
}

export function withUndoHistory(
  reducer: (
    state: DashboardState | undefined,
    action: UnknownAction,
  ) => DashboardState,
) {
  return (
    state: DashboardState | undefined,
    action: UnknownAction,
  ): DashboardState => {
    if (state != null && (action.type === UNDO || action.type === REDO)) {
      const [from, to] =
        action.type === UNDO
          ? [history.past, history.future]
          : [history.future, history.past];
      const snapshot = from.pop();
      const current = takeSnapshot(state);
      if (snapshot == null || current == null) {
        return state;
      }
      to.push(current);
      history.lastChangeAt = 0;
      return restore(state, snapshot);
    }

    const next = reducer(state, action);
    if (state == null || state.editingDashboard == null) {
      clearHistory();
      return next;
    }
    if (next.editingDashboard == null) {
      clearHistory();
      return next;
    }
    const before = takeSnapshot(state);
    const after = takeSnapshot(next);
    if (
      before == null ||
      after == null ||
      before.dashboard.id !== after.dashboard.id ||
      isSameContent(before, after)
    ) {
      return next;
    }
    const now = Date.now();
    if (now - history.lastChangeAt > STEP_GAP_MS) {
      history.past = [...history.past, before].slice(-MAX_STEPS);
    }
    history.lastChangeAt = now;
    history.future = [];
    return next;
  };
}

/** Undoes, or redoes, a change, and loads the results of the cards that come back changed */
export const stepDashboardHistory =
  (direction: "undo" | "redo") => (dispatch: Dispatch, getState: GetState) => {
    dispatch({ type: direction === "undo" ? UNDO : REDO });
    const { dashboard } = getState();
    const id = dashboard.dashboardId;
    const dashcardIds =
      id == null ? [] : (dashboard.dashboards[id]?.dashcards ?? []);
    dashcardIds.forEach((dashcardId) => {
      const dashcard = dashboard.dashcards[dashcardId];
      if (
        dashcard == null ||
        dashcard.isRemoved ||
        !isQuestionDashCard(dashcard)
      ) {
        return;
      }
      const results = dashboard.dashcardData[dashcardId] ?? {};
      [dashcard.card, ...(dashcard.series ?? [])].forEach((card) => {
        if (results[card.id] == null) {
          dispatch(fetchCardData(card, dashcard));
        }
      });
    });
  };
