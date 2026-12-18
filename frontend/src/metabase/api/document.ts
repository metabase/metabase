/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { Api } from "metabase/api/api";
import { idTag, listTag } from "metabase/api/tags";
import {
  handleLoadedByEntityId,
  handleQueryFulfilled,
} from "metabase/api/utils/lifecycle";
import type {
  CopyDocumentRequest,
  CreateDocumentRequest,
  DeleteDocumentRequest,
  Document,
  GetDocumentRequest,
  GetPublicDocument,
  UpdateDocumentRequest,
} from "metabase-types/api";

export const documentApi = Api.injectEndpoints({
  endpoints: (builder) => ({
    getDocument: builder.query<Document, GetDocumentRequest>({
      query: ({ id }) => ({
        method: "GET",
        url: `/api/document/${id}`,
      }),
      providesTags: (document) =>
        document ? [idTag("document", document.id)] : [],
      onQueryStarted: ({ id, ...params }, { dispatch, queryFulfilled }) =>
        handleLoadedByEntityId(id, queryFulfilled, (doc) =>
          dispatch(
            documentApi.util.upsertQueryEntries([
              {
                endpointName: "getDocument",
                arg: { ...params, id: doc.id },
                value: doc,
              },
            ]),
          ),
        ),
    }),
    createDocument: builder.mutation<Document, CreateDocumentRequest>({
      query: (body) => ({
        method: "POST",
        url: "/api/document",
        body,
      }),
      invalidatesTags: (_, error) => (error ? [] : [listTag("document")]),
      onQueryStarted: (_props, { dispatch, queryFulfilled }) =>
        handleQueryFulfilled(queryFulfilled, (data) =>
          dispatch(
            documentApi.util.upsertQueryData(
              "getDocument",
              { id: data.id },
              data,
            ),
          ),
        ),
    }),
    updateDocument: builder.mutation<Document, UpdateDocumentRequest>({
      query: (document) => ({
        method: "PUT",
        url: `/api/document/${document.id}`,
        body: document,
      }),
      invalidatesTags: (_, error, { id }) =>
        !error
          ? [
              listTag("document"),
              idTag("document", id),
              listTag("revision"),
              // archiving a document resolves any content-diagnostics finding for it
              listTag("content-diagnostics-finding"),
            ]
          : [],
      onQueryStarted: (_props, { dispatch, queryFulfilled }) =>
        handleQueryFulfilled(queryFulfilled, (data) =>
          dispatch(
            documentApi.util.upsertQueryData(
              "getDocument",
              { id: data.id },
              data,
            ),
          ),
        ),
    }),
    deleteDocument: builder.mutation<void, DeleteDocumentRequest>({
      query: (document) => ({
        method: "DELETE",
        url: `/api/document/${document.id}`,
      }),
      invalidatesTags: (_, error, { id }) =>
        !error ? [listTag("document"), idTag("document", id)] : [],
    }),
    copyDocument: builder.mutation<Document, CopyDocumentRequest>({
      query: ({ id, ...body }) => ({
        method: "POST",
        url: `/api/document/${id}/copy`,
        body,
      }),
      invalidatesTags: (_, error) => (error ? [] : [listTag("document")]),
      onQueryStarted: (_props, { dispatch, queryFulfilled }) =>
        handleQueryFulfilled(queryFulfilled, (data) =>
          dispatch(
            documentApi.util.upsertQueryData(
              "getDocument",
              { id: data.id },
              data,
            ),
          ),
        ),
    }),
    listPublicDocuments: builder.query<GetPublicDocument[], void>({
      query: () => ({
        method: "GET",
        url: "/api/document/public",
      }),
      providesTags: (result = []) => [
        ...result.map((res) => idTag("public-document", res.id)),
        listTag("public-document"),
      ],
    }),
    createDocumentPublicLink: builder.mutation<
      Pick<Document, "id"> & { uuid: Document["public_uuid"] },
      Pick<Document, "id">
    >({
      query: ({ id }) => ({
        method: "POST",
        url: `/api/document/${id}/public-link`,
      }),
      invalidatesTags: (_, error, { id }) =>
        !error ? [listTag("public-document"), idTag("document", id)] : [],
      transformResponse: ({ uuid }, _meta, { id }) => ({
        id,
        uuid,
      }),
    }),
    deleteDocumentPublicLink: builder.mutation<
      Pick<Document, "id">,
      Pick<Document, "id">
    >({
      query: ({ id }) => ({
        method: "DELETE",
        url: `/api/document/${id}/public-link`,
      }),
      transformResponse: (_baseQueryReturnValue, _meta, { id }) => ({ id }),
      invalidatesTags: (_, error, { id }) =>
        !error
          ? [
              listTag("public-document"),
              idTag("public-document", id),
              idTag("document", id),
            ]
          : [],
    }),
  }),
});

export const {
  useGetDocumentQuery,
  useLazyGetDocumentQuery,
  useCreateDocumentMutation,
  useUpdateDocumentMutation,
  useDeleteDocumentMutation,
  useCopyDocumentMutation,
  useListPublicDocumentsQuery,
  useCreateDocumentPublicLinkMutation,
  useDeleteDocumentPublicLinkMutation,
} = documentApi;
