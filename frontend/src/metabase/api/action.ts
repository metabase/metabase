import _ from "underscore";

import type {
  ActionExecutionResult,
  ActionTestResult,
  CreateActionRequest,
  CreateHttpActionRequest,
  ExecuteActionRequest,
  ExecuteDashcardActionRequest,
  ExecuteUnsavedActionRequest,
  GetActionRequest,
  HttpAction,
  ListActionsRequest,
  ListHttpActionsRequest,
  ParametersForActionExecution,
  PrefetchActionValuesRequest,
  PrefetchDashcardValuesRequest,
  ResolveHttpActionRequest,
  ResolvedHttpAction,
  TestHttpActionRequest,
  UpdateActionRequest,
  UpdateHttpActionRequest,
  WritebackAction,
  WritebackActionId,
} from "metabase-types/api";
import type { GetPublicAction } from "metabase-types/api/actions";

import { Api } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideActionListTags,
  provideActionTags,
} from "./tags";

const HTTP_ACTION_TYPES = ["http_action", "http_action_provider"] as const;

// The secrets and env values a list shows depend on which actions use them.
const HTTP_ACTION_CHANGE_TAGS = [
  listTag("action"),
  listTag("http-request-secret"),
  listTag("http-request-env"),
];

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
        invalidateTags(error, [
          listTag("action"),
          idTag("action", id),
          listTag("http-request-secret"),
          listTag("http-request-env"),
        ]),
    }),
    listHttpActions: builder.query<HttpAction[], ListHttpActionsRequest | void>(
      {
        // The list serves one type at a time, and an HTTP action has one of two.
        queryFn: async (params, _api, _extra, fetchWithBQ) => {
          const [requests, providers] = await Promise.all(
            HTTP_ACTION_TYPES.map((type) =>
              fetchWithBQ({
                method: "GET",
                url: "/api/action",
                params: { ...params, type },
              }),
            ),
          );
          if (requests.error) {
            return { error: requests.error };
          }
          if (providers.error) {
            return { error: providers.error };
          }
          // fetchWithBQ does not type its data
          const lists = [requests.data, providers.data] as HttpAction[][];
          return { data: lists.flat() };
        },
        providesTags: (actions = []) => [
          listTag("action"),
          ...actions.map((action) => idTag("action", action.id)),
        ],
      },
    ),
    getHttpAction: builder.query<HttpAction, GetActionRequest>({
      query: ({ id }) => ({
        method: "GET",
        url: `/api/action/${id}`,
      }),
      // a secret or env write changes the status of an action, and invalidates the list
      providesTags: (action) => [
        listTag("action"),
        ...(action ? [idTag("action", action.id)] : []),
      ],
    }),
    createHttpAction: builder.mutation<HttpAction, CreateHttpActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/action",
        body,
      }),
      invalidatesTags: (_action, error) =>
        invalidateTags(error, HTTP_ACTION_CHANGE_TAGS),
    }),
    updateHttpAction: builder.mutation<HttpAction, UpdateHttpActionRequest>({
      query: ({ id, ...body }) => ({
        method: "PUT",
        url: `/api/action/${id}`,
        body,
      }),
      invalidatesTags: (_action, error, { id }) =>
        invalidateTags(error, [
          ...HTTP_ACTION_CHANGE_TAGS,
          idTag("action", id),
        ]),
    }),
    testAction: builder.mutation<ActionTestResult, TestHttpActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/action/test",
        body,
      }),
    }),
    // a query, though it's a POST: it reads only the built-in templates, so its answer is the same for the same body
    resolveHttpAction: builder.query<
      ResolvedHttpAction,
      ResolveHttpActionRequest
    >({
      query: (body) => ({
        method: "POST",
        url: "/api/action/resolve",
        body,
      }),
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
      query: ({ id, parameters, requestId }) => ({
        method: "POST",
        url: `/api/action/${id}/execute`,
        body: { parameters },
        headers:
          requestId === undefined
            ? undefined
            : // eslint-disable-next-line metabase/no-literal-metabase-strings -- HTTP header name
              { "X-Metabase-Request-Id": requestId },
      }),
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
  useListHttpActionsQuery,
  useGetHttpActionQuery,
  useCreateHttpActionMutation,
  useUpdateHttpActionMutation,
  useTestActionMutation,
  useResolveHttpActionQuery,
  useCreateActionPublicLinkMutation,
  useDeleteActionPublicLinkMutation,
  useExecuteActionMutation,
  endpoints: {
    listPublicActions,
    deleteActionPublicLink,
    createActionPublicLink,
    executeAction,
    executeUnsavedAction,
    prefetchActionValues,
    executeDashcardAction,
    prefetchDashcardValues,
  },
} = actionApi;
