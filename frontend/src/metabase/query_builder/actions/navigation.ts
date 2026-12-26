import type { ThunkDispatch, UnknownAction } from "@reduxjs/toolkit";
import _ from "underscore";

import { customExpressionApi } from "metabase/api";
import { createThunkAction } from "metabase/redux";
import type { Dispatch, State } from "metabase/redux/store";
import type { Action, Location } from "metabase/router";
import { isObject, isQuestionCard } from "metabase-types/guards";

import { resetQuestionHistory, resetUIControls } from "../store/actions";
import {
  getCard,
  getDatasetEditorTab,
  getQueryBuilderMode,
  getQuestionHistorySnapshot,
  getZoomedObjectId,
} from "../store/selectors";
import { getQueryBuilderModeFromLocation } from "../typed-utils";

import { setCardAndRun } from "./core/core";
import { type QueryParams, initializeQB } from "./core/initializeQB";
import { recordQuestionChange } from "./history/record";
import { resetRowZoom } from "./object-detail";
import { cancelQuery } from "./querying";
import { setCurrentState } from "./state";
import { setQueryBuilderMode } from "./ui";
import { zoomInRow } from "./zoom";

export const POP_STATE = "metabase/qb/POP_STATE";
export const popState = createThunkAction(
  POP_STATE,
  (location: Location<unknown>) => async (dispatch, getState) => {
    dispatch(cancelQuery());

    const state = isObject(location.state) ? location.state : {};
    const objectId =
      typeof state.objectId === "number" || typeof state.objectId === "string"
        ? state.objectId
        : undefined;
    const zoomedObjectId = getZoomedObjectId(getState());
    if (zoomedObjectId) {
      // The POP has already committed, so `location` is the entry we navigated
      // to; its state/search hold the object we were previously zoomed into.
      const previouslyZoomedObjectId =
        objectId || new URLSearchParams(location.search).get("objectId");

      if (
        previouslyZoomedObjectId &&
        zoomedObjectId !== previouslyZoomedObjectId
      ) {
        dispatch(zoomInRow({ objectId: previouslyZoomedObjectId }));
      } else {
        dispatch(resetRowZoom());
      }
      return;
    }

    // Ad hoc question URLs can omit visualization settings.
    const historyCard =
      isObject(state.card) && state.card.visualization_settings === undefined
        ? { ...state.card, visualization_settings: {} }
        : state.card;
    if (isQuestionCard(historyCard)) {
      const historyState = {
        card: historyCard,
        cardId: typeof state.cardId === "number" ? state.cardId : undefined,
        questionVisitId:
          typeof state.questionVisitId === "string"
            ? state.questionVisitId
            : undefined,
        objectId,
      };
      const card = getCard(getState());
      if (!_.isEqual(card, state.card)) {
        const isEmptyQuery = !historyState.card.dataset_query.database;

        if (isEmptyQuery) {
          // We are being navigated back to empty notebook editor without data source selected.
          // Reset QB state to avoid showing any data or errors from "future" history states.
          // Do not run the question as the query without data source is invalid.
          await dispatch(initializeQB(location, {}));
        } else {
          const previousQuestionVisitId =
            getState().qb.currentState?.questionVisitId;
          const isSameVisit =
            previousQuestionVisitId !== undefined &&
            previousQuestionVisitId === historyState.questionVisitId;
          const snapshotBeforePop = getQuestionHistorySnapshot(getState());

          await dispatch(
            setCardAndRun(historyState.card, { shouldUpdateUrl: false }),
          );
          await dispatch(setCurrentState(historyState));

          const isArchived = getCard(getState())?.archived;
          await dispatch(
            resetUIControls({ keepSummarySidebar: isSameVisit && !isArchived }),
          );

          if (isSameVisit) {
            dispatch(
              recordQuestionChange(snapshotBeforePop, {
                source: "browser-history",
              }),
            );
          } else {
            dispatch(resetQuestionHistory());
          }
        }
      } else {
        await dispatch(setCurrentState(historyState));
      }
    }

    const {
      queryBuilderMode: queryBuilderModeFromURL,
      datasetEditorTab: datasetEditorTabFromURL,
      ...uiControls
    } = getQueryBuilderModeFromLocation(location);

    if (
      getQueryBuilderMode(getState()) !== queryBuilderModeFromURL ||
      getDatasetEditorTab(getState()) !== datasetEditorTabFromURL
    ) {
      await dispatch(
        setQueryBuilderMode(queryBuilderModeFromURL, {
          datasetEditorTab: datasetEditorTabFromURL,
          ...uiControls,
          shouldUpdateUrl: false,
        }),
      );
    }

    if (objectId) {
      await dispatch(zoomInRow({ objectId }));
    }
  },
);

const getURL = (location: Location, { includeMode = false } = {}) =>
  // strip off trailing queryBuilderMode
  (includeMode
    ? location.pathname
    : location.pathname.replace(/\/(notebook|view)$/, "")) +
  location.search +
  location.hash;

// Logic for handling location changes, dispatched by top-level QueryBuilder component
export const locationChanged =
  (
    location: Location,
    nextLocation: Location,
    nextParams: QueryParams,
    navigationType: Action,
  ) =>
  (dispatch: Dispatch) => {
    if (location !== nextLocation) {
      // Treat both undefined and null as "no state" — the browser leaves
      // `history.state` as null for navigations the app didn't initiate (typed
      // URLs, browser hash changes, cy.visit), while `updateUrl` always sets a
      // `state.card` object.
      const isExternalUrlChange = nextLocation.state == null;
      const urlChanged =
        getURL(nextLocation, { includeMode: true }) !==
        getURL(location, { includeMode: true });
      if (navigationType === "POP") {
        dispatch(cancelSummaryFormulaRequests());
        if (urlChanged) {
          // the browser forward/back button was pressed
          dispatch(popState(nextLocation));
          // POP without state means navigation to an externally-set URL (eg.
          // typing into the address bar, or a hash-only navigation that the
          // browser handled without a full page reload). Re-run init so the
          // QB picks up the new query.
          if (isExternalUrlChange) {
            dispatch(initializeQB(nextLocation, nextParams));
          }
        }
      } else if (
        (navigationType === "PUSH" || navigationType === "REPLACE") &&
        // ignore PUSH/REPLACE with `state` because they were initiated by the `updateUrl` action
        isExternalUrlChange
      ) {
        // a link to a different qb url was clicked
        dispatch(initializeQB(nextLocation, nextParams));
      }
    }
  };

export const cancelSummaryFormulaRequests =
  () => (dispatch: ThunkDispatch<State, unknown, UnknownAction>) =>
    dispatch(customExpressionApi.util.getRunningMutationsThunk())
      .filter(({ arg }) => arg.endpointName === "generateCustomExpression")
      .forEach((request) => request.abort());
