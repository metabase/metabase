import { handleQueryFulfilled } from "metabase/api/utils/lifecycle";
import type {
  ActionProvider,
  ActionTestResult,
  CreateHttpActionRequest,
  GetActionRequest,
  HttpAction,
  InvalidateHttpActionCacheResponse,
  ListHttpActionsRequest,
  ResolveHttpActionRequest,
  ResolvedHttpAction,
  TestHttpActionRequest,
  UpdateHttpActionRequest,
  WritebackActionId,
} from "metabase-types/api";

import { EnterpriseApi } from "./api";
import {
  idTag,
  invalidateTags,
  listTag,
  provideHttpActionListTags,
  provideHttpActionTags,
} from "./tags";

const HTTP_ACTION_TYPES = ["http_action", "http_action_provider"] as const;

// The secrets and env values a list shows depend on which actions use them.
const HTTP_ACTION_CHANGE_TAGS = [
  listTag("action"),
  listTag("http-request-secret"),
  listTag("http-request-env"),
];

export const httpActionApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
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
        providesTags: (actions = []) => provideHttpActionListTags(actions),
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
        ...(action ? provideHttpActionTags(action) : []),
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
    deleteHttpAction: builder.mutation<void, WritebackActionId>({
      query: (id) => ({
        method: "DELETE",
        url: `/api/action/${id}`,
      }),
      invalidatesTags: (_, error, id) =>
        invalidateTags(error, [
          ...HTTP_ACTION_CHANGE_TAGS,
          idTag("action", id),
        ]),
    }),
    // runtime state, not an edit, so the action's definition and lists stay as they are
    invalidateHttpActionCache: builder.mutation<
      InvalidateHttpActionCacheResponse,
      { id: WritebackActionId }
    >({
      query: ({ id }) => ({
        method: "POST",
        url: `/api/ee/http-action/${id}/cache/invalidate`,
      }),
      onQueryStarted: ({ id }, { dispatch, queryFulfilled }) =>
        handleQueryFulfilled(queryFulfilled, ({ cache_invalidated_at }) =>
          dispatch(
            httpActionApi.util.updateQueryData(
              "getHttpAction",
              { id },
              (draft) => {
                draft.cache_invalidated_at = cache_invalidated_at;
              },
            ),
          ),
        ),
    }),
    testAction: builder.mutation<ActionTestResult, TestHttpActionRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/ee/http-action/test",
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
        url: "/api/ee/http-action/resolve",
        body,
      }),
    }),
    listActionProviders: builder.query<ActionProvider[], void>({
      query: () => ({
        method: "GET",
        url: "/api/ee/http-action/template",
      }),
    }),
  }),
});

export const {
  useListHttpActionsQuery,
  useGetHttpActionQuery,
  useCreateHttpActionMutation,
  useUpdateHttpActionMutation,
  useDeleteHttpActionMutation,
  useInvalidateHttpActionCacheMutation,
  useTestActionMutation,
  useResolveHttpActionQuery,
  useListActionProvidersQuery,
} = httpActionApi;
