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
  ExecuteUnsavedActionRequest,
  GetActionRequest,
  HttpActionRead,
  HttpActionTestParameters,
  ListActionsRequest,
  ParametersForActionExecution,
  PrefetchActionValuesRequest,
  PrefetchDashcardValuesRequest,
  QueryHttpActionPagesRequest,
  QueryHttpActionRequest,
  UpdateActionRequest,
  WritebackAction,
  WritebackActionId,
} from "metabase-types/api";
import type { GetPublicAction } from "metabase-types/api/actions";
import { isObject } from "metabase-types/guards";

import { Api, type baseQuery } from "./api";
import { parseSeconds } from "./client/errors";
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

type RunActionRequest = {
  id: WritebackActionId | BaseEntityId;
  body: Record<string, unknown>;
  headers?: Record<string, string>;
};

/** Runs an action on the raw response: `toData` gets a success's headers, and an error keeps its own, such as an HTTP action's `Retry-After`. */
async function runAction<TData>(
  runBaseQuery: (
    args: Parameters<typeof baseQuery>[0],
  ) => ReturnType<typeof baseQuery>,
  { id, body, headers }: RunActionRequest,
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

/** `fetchedAt` comes from the result's age, not a server clock; without both of the server's headers the result isn't kept. */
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

export const isUnexpiredRead = (read: HttpActionRead | undefined): boolean =>
  read !== undefined && Date.now() < read.fetchedAt + read.ttlSeconds * 1000;

// An app may read per row or per keystroke, so what no reader holds goes after
// this many seconds, before its TTL if that is longer.
const UNUSED_READ_SECONDS = 300;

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
      queryFn: (
        { id, parameters, requestId },
        _api,
        _extraOptions,
        baseQuery,
      ) =>
        runAction(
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
        runAction(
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
      forceRefetch: ({ endpointState }) =>
        endpointState?.status === QueryStatus.rejected ||
        // RTK types every entry's data as unknown; this entry's is this endpoint's result
        !isUnexpiredRead(endpointState?.data as HttpActionRead | undefined),
      keepUnusedDataFor: UNUSED_READ_SECONDS,
    }),
    queryHttpActionPages: builder.infiniteQuery<
      HttpActionRead,
      QueryHttpActionPagesRequest,
      HttpActionTestParameters
    >({
      infiniteQueryOptions: {
        // Unused: each read passes its first page's parameters.
        initialPageParam: {},
        getNextPageParam: (
          lastPage,
          pages,
          _lastPageParams,
          pageParams,
          { getNextParams },
        ) =>
          getNextParams(
            lastPage.result,
            pages.map(({ result }) => result),
            pageParams,
          ),
      },
      // Each page is a read of `queryHttpAction`, so that a page that hasn't
      // expired comes from memory, and every reader of a page shares it.
      queryFn: async (
        { queryArg: { id, maxTtlSeconds, fresh, skipMemory }, pageParam },
        { dispatch },
      ): Promise<QueryReturnValue<HttpActionRead, unknown, undefined>> => {
        const args = { id, parameters: pageParam, maxTtlSeconds, fresh };
        if (fresh === true) {
          // A read in flight would answer this one, without `fresh`.
          await dispatch(
            actionApi.util.getRunningQueryThunk("queryHttpAction", args),
          );
        }
        const read = dispatch(
          actionApi.endpoints.queryHttpAction.initiate(args, {
            forceRefetch: fresh === true || skipMemory === true,
          }),
        );
        try {
          return { data: await read.unwrap() };
        } catch (error) {
          return { error };
        } finally {
          read.unsubscribe();
        }
      },
      serializeQueryArgs: ({ endpointName, endpointDefinition, queryArgs }) =>
        defaultSerializeQueryArgs({
          endpointName,
          endpointDefinition,
          queryArgs: _.pick(queryArgs, "listId", "id", "parameters"),
        }),
      keepUnusedDataFor: UNUSED_READ_SECONDS,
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
    queryHttpAction,
    queryHttpActionPages,
    executeUnsavedAction,
    prefetchActionValues,
    executeDashcardAction,
    prefetchDashcardValues,
  },
} = actionApi;
