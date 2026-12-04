import {
  type QueryReturnValue,
  QueryStatus,
  defaultSerializeQueryArgs,
} from "@reduxjs/toolkit/query/react";
import _ from "underscore";

import type {
  ActionExecutionResult,
  BaseEntityId,
  CreateActionRequest,
  ExecuteActionRequest,
  ExecuteDashcardActionRequest,
  ExecuteHttpActionRequest,
  ExecuteUnsavedActionRequest,
  GetActionRequest,
  HttpActionRead,
  ListActionsRequest,
  ParametersForActionExecution,
  PrefetchActionValuesRequest,
  PrefetchDashcardValuesRequest,
  QueryHttpActionRequest,
  UpdateActionRequest,
  WritebackAction,
  WritebackActionId,
} from "metabase-types/api";
import type { GetPublicAction } from "metabase-types/api/actions";
import { isObject } from "metabase-types/guards";

import { Api, type baseQuery } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideActionListTags,
  provideActionTags,
} from "./tags";

/* eslint-disable metabase/no-literal-metabase-strings -- HTTP header names */
const REQUEST_ID_HEADER = "X-Metabase-Request-Id";
const RESULT_AGE_HEADER = "X-Metabase-Result-Age";
const RESULT_TTL_HEADER = "X-Metabase-Result-TTL";
/* eslint-enable metabase/no-literal-metabase-strings */

type RunHttpActionRequest = {
  id: WritebackActionId | BaseEntityId;
  body: Record<string, unknown>;
  headers?: Record<string, string>;
};

/**
 * Runs an HTTP action through `runBaseQuery` on the raw response, so that the
 * headers of a success reach `toData`, and an error keeps its own, such as
 * `Retry-After`.
 */
async function runHttpAction<TData>(
  runBaseQuery: (
    args: Parameters<typeof baseQuery>[0],
  ) => ReturnType<typeof baseQuery>,
  { id, body, headers }: RunHttpActionRequest,
  toData: (result: ActionExecutionResult, headers: Headers) => TData,
): Promise<QueryReturnValue<TData, unknown, undefined>> {
  const { data: response, error } = await runBaseQuery({
    method: "POST",
    url: `/api/action/${id}/execute`,
    body,
    headers,
    rawResponse: true,
  });

  if (error !== undefined) {
    return { error };
  }

  if (!(response instanceof Response)) {
    return { error: new Error("Expected the raw execute response") };
  }

  try {
    const result: unknown = await response.json();

    return isObject(result)
      ? { data: toData(result, response.headers) }
      : { error: new Error("Expected an action result") };
  } catch (parseError) {
    return { error: parseError };
  }
}

const parseSeconds = (value: string | null): number | null =>
  value !== null && /^\d+$/.test(value) ? Number(value) : null;

/**
 * `fetchedAt` is the receipt less the result's age, so no server clock is
 * compared. Without both of the server's headers nothing says how long the
 * result may be kept, so it isn't.
 */
function toHttpActionRead(
  result: ActionExecutionResult,
  headers: Headers,
  maxTtlSeconds: number,
): HttpActionRead {
  const ageSeconds = parseSeconds(headers.get(RESULT_AGE_HEADER));
  const ttlSeconds = parseSeconds(headers.get(RESULT_TTL_HEADER));

  return {
    result,
    fetchedAt: Date.now() - (ageSeconds ?? 0) * 1000,
    ttlSeconds:
      ageSeconds === null || ttlSeconds === null
        ? 0
        : Math.min(ttlSeconds, maxTtlSeconds),
  };
}

const isUnexpiredRead = (read: HttpActionRead | undefined): boolean =>
  read !== undefined && Date.now() < read.fetchedAt + read.ttlSeconds * 1000;

export const actionApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    listActions: builder.query<WritebackAction[], ListActionsRequest>({
      query: (params) => ({
        method: "GET",
        url: `/api/action`,
        params,
      }),
      providesTags: (collections = []) => provideActionListTags(collections),
    }),
    getAction: builder.query<WritebackAction, GetActionRequest>({
      query: ({ id }) => ({
        method: "GET",
        url: `/api/action/${id}`,
      }),
      providesTags: (action) => (action ? provideActionTags(action) : []),
    }),
    createAction: builder.mutation<WritebackAction, CreateActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/action",
        body,
      }),
      invalidatesTags: (action, error) =>
        action ? invalidateTags(error, [listTag("action")]) : [],
    }),
    updateAction: builder.mutation<WritebackAction, UpdateActionRequest>({
      query: (body) => ({
        method: "PUT",
        url: `/api/action/${body.id}`,
        body: _.pick(body, [
          "id",
          "archived",
          "collection_id",
          "dataset_query",
          "description",
          "kind",
          "model_id",
          "name",
          "parameter_mappings",
          "parameters",
          "table_id",
          "visualization_settings",
        ]),
      }),
      invalidatesTags: (action, error) =>
        action
          ? invalidateTags(error, [
              listTag("action"),
              idTag("action", action.id),
            ])
          : [],
      onQueryStarted: async (
        { id, ...patch },
        { dispatch, queryFulfilled },
      ) => {
        const patchResult = dispatch(
          actionApi.util.updateQueryData("getAction", { id }, (draft) => {
            Object.assign(draft, patch);
          }),
        );
        try {
          await queryFulfilled;
        } catch {
          patchResult.undo();
        }
      },
    }),
    deleteAction: builder.mutation<WritebackAction, WritebackActionId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/action/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [listTag("action"), idTag("action", id)]),
    }),
    listPublicActions: builder.query<GetPublicAction[], void>({
      query: () => ({
        method: "GET",
        url: "/api/action/public",
      }),
      providesTags: (actions = []) => [
        ...actions.map((action) => idTag("public-action", action.id)),
        listTag("public-action"),
      ],
    }),
    deleteActionPublicLink: builder.mutation<void, { id: WritebackActionId }>({
      query: ({ id }) => ({
        method: "DELETE",
        url: `/api/action/${id}/public_link`,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("public-action"),
          idTag("public-action", id),
          listTag("action"),
          idTag("action", id),
        ]),
    }),
    createActionPublicLink: builder.mutation<
      { uuid: string },
      { id: WritebackActionId }
    >({
      query: ({ id }) => ({
        method: "POST",
        url: `/api/action/${id}/public_link`,
      }),
      invalidatesTags: (_, error, { id }) =>
        invalidateTags(error, [
          listTag("public-card"),
          listTag("action"),
          idTag("action", id),
        ]),
    }),
    executeAction: builder.mutation<
      ActionExecutionResult,
      ExecuteActionRequest
    >({
      query: ({ id, parameters }) => ({
        method: "POST",
        url: `/api/action/${id}/execute`,
        body: { parameters },
      }),
    }),
    executeHttpAction: builder.mutation<
      ActionExecutionResult,
      ExecuteHttpActionRequest
    >({
      queryFn: (
        { id, parameters, requestId },
        _api,
        _extraOptions,
        baseQuery,
      ) =>
        runHttpAction(
          baseQuery,
          {
            id,
            body: { parameters },
            headers:
              requestId === undefined
                ? undefined
                : { [REQUEST_ID_HEADER]: requestId },
          },
          (result) => result,
        ),
    }),
    queryHttpAction: builder.query<HttpActionRead, QueryHttpActionRequest>({
      queryFn: (
        { id, parameters, maxTtlSeconds, fresh },
        _api,
        _extraOptions,
        baseQuery,
      ) =>
        runHttpAction(
          baseQuery,
          { id, body: { parameters, read: true, fresh } },
          (result, headers) => toHttpActionRead(result, headers, maxTtlSeconds),
        ),
      serializeQueryArgs: ({ endpointName, endpointDefinition, queryArgs }) =>
        defaultSerializeQueryArgs({
          endpointName,
          endpointDefinition,
          queryArgs: _.pick(queryArgs, "id", "parameters"),
        }),
      // RTK keeps the data of an entry whose last read failed, and would answer
      // a new reader with that read's error until the data expires.
      forceRefetch: ({ currentArg, endpointState }) =>
        currentArg?.fresh === true ||
        currentArg?.skipMemory === true ||
        endpointState?.status === QueryStatus.rejected ||
        // RTK types every entry's data as unknown; this entry's is this endpoint's result
        !isUnexpiredRead(endpointState?.data as HttpActionRead | undefined),
      // An app may read per row or per keystroke, so what no reader holds goes
      // after this many seconds, before its TTL if that is longer.
      keepUnusedDataFor: 300,
    }),
    executeUnsavedAction: builder.mutation<
      ActionExecutionResult,
      ExecuteUnsavedActionRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/action/execute",
        body,
      }),
    }),
    prefetchActionValues: builder.query<
      ParametersForActionExecution,
      PrefetchActionValuesRequest
    >({
      query: ({ id, parameters }) => ({
        method: "POST",
        url: `/api/action/${id}/execute/values`,
        body: { parameters },
      }),
      // Prefetch is an imperative fetch-and-discard with row-specific params
      // that rarely repeat, so there's nothing to gain from caching entries.
      keepUnusedDataFor: 0,
    }),
    executeDashcardAction: builder.mutation<
      ActionExecutionResult,
      ExecuteDashcardActionRequest
    >({
      query: ({ dashboardId, dashcardId, modelId, parameters }) => ({
        method: "POST",
        url: `/api/dashboard/${dashboardId}/dashcard/${dashcardId}/execute`,
        body: { modelId, parameters },
      }),
    }),
    prefetchDashcardValues: builder.query<
      ParametersForActionExecution,
      PrefetchDashcardValuesRequest
    >({
      query: ({ dashboardId, dashcardId, parameters }) => ({
        method: "POST",
        url: `/api/dashboard/${dashboardId}/dashcard/${dashcardId}/execute/values`,
        body: { parameters },
      }),
      // Prefetch is an imperative fetch-and-discard with per-dashcard params
      // that rarely repeat, so there's nothing to gain from caching entries.
      keepUnusedDataFor: 0,
    }),
  }),
});

export const {
  useGetActionQuery,
  useListActionsQuery,
  useListPublicActionsQuery,
  useCreateActionMutation,
  useUpdateActionMutation,
  useDeleteActionMutation,
  useCreateActionPublicLinkMutation,
  useDeleteActionPublicLinkMutation,
  useExecuteActionMutation,
  endpoints: {
    listPublicActions,
    deleteActionPublicLink,
    createActionPublicLink,
    executeAction,
    executeHttpAction,
    queryHttpAction,
    executeUnsavedAction,
    prefetchActionValues,
    executeDashcardAction,
    prefetchDashcardValues,
  },
} = actionApi;
