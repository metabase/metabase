/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import {
  type ThunkDispatch,
  type UnknownAction,
  createAction,
  createReducer,
} from "@reduxjs/toolkit";

import { databaseApi } from "metabase/api";
import { runRtkEndpoint } from "metabase/api/utils/run-rtk-endpoint";
import { databaseFetched } from "metabase/metadata-store";
import { combineReducers } from "metabase/redux";
import { createDatabase } from "metabase/redux/databases";
import type { Dispatch, State } from "metabase/redux/store";
import { navigate } from "metabase/router";
import type { DatabaseData, DatabaseId } from "metabase-types/api";

const DELETE_DATABASE = createAction<{ databaseId: DatabaseId }>(
  "metabase/admin/databases/DELETE_DATABASE",
);
const DELETE_DATABASE_STARTED = createAction<{ databaseId: DatabaseId }>(
  "metabase/admin/databases/DELETE_DATABASE_STARTED",
);
const DELETE_DATABASE_FAILED = createAction<{
  databaseId: DatabaseId;
  error: unknown;
}>("metabase/admin/databases/DELETE_DATABASE_FAILED");

const getRunningDatabaseUpdates = (
  dispatch: ThunkDispatch<State, unknown, UnknownAction>,
) =>
  dispatch(databaseApi.util.getRunningMutationsThunk()).filter(
    ({ arg }) => arg.endpointName === "updateDatabase",
  );

export const updateDatabase = function (database: DatabaseData) {
  return async function (
    dispatch: ThunkDispatch<State, unknown, UnknownAction>,
  ) {
    // The endpoint reads, merges and rewrites the settings, so of two updates at the same time one can be lost.
    // Nothing is awaited between the last check and the request, so two waiting updates can't both start.
    for (
      let updates = getRunningDatabaseUpdates(dispatch);
      updates.length > 0;
      updates = getRunningDatabaseUpdates(dispatch)
    ) {
      await Promise.all(updates);
    }
    const result = await runRtkEndpoint(
      database,
      dispatch,
      databaseApi.endpoints.updateDatabase,
    );
    dispatch(databaseFetched(result));
    return result;
  };
};

export const saveDatabase = function (database: DatabaseData) {
  return async function (dispatch: Dispatch) {
    const isUnsavedDatabase = !database.id;
    if (isUnsavedDatabase) {
      return await dispatch(createDatabase(database));
    } else {
      return await dispatch(updateDatabase(database));
    }
  };
};

export const deleteDatabase = function (databaseId: DatabaseId) {
  return async function (dispatch: Dispatch) {
    try {
      dispatch(DELETE_DATABASE_STARTED({ databaseId }));
      await runRtkEndpoint(
        databaseId,
        dispatch,
        databaseApi.endpoints.deleteDatabase,
      );
      navigate("/admin/databases/");

      dispatch(DELETE_DATABASE({ databaseId }));
    } catch (error) {
      dispatch(DELETE_DATABASE_FAILED({ databaseId, error }));
      throw error;
    }
  };
};

export const databasesReducer = combineReducers({
  deletionError: createReducer<null | unknown>(null, (builder) => {
    builder.addCase(
      DELETE_DATABASE_FAILED,
      (_state, action) => action.payload.error,
    );
  }),
  // Unjustified type cast. FIXME
  deletes: createReducer([] as DatabaseId[], (builder) => {
    builder
      .addCase(DELETE_DATABASE_STARTED, (state, action) =>
        state.concat([action.payload.databaseId]),
      )
      .addCase(DELETE_DATABASE_FAILED, (state, action) =>
        state.filter((dbId) => dbId !== action.payload.databaseId),
      )
      .addCase(DELETE_DATABASE, (state, action) =>
        state.filter((dbId) => dbId !== action.payload.databaseId),
      );
  }),
});
