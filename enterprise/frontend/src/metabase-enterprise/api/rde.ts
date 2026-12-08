import { listTag, tag } from "metabase/api/tags";
import type { ApiKey, DatabaseId } from "metabase-types/api";

import { EnterpriseApi } from "./api";

export type RdeConnectionSummary = {
  site_url: string | null;
  site_name: string;
  user_email: string;
  handoff_enabled: boolean;
  has_licence_token: boolean;
  git_sync: {
    enabled: boolean;
    url: string | null;
    branch: string | null;
    has_token: boolean;
  };
  databases: {
    id: DatabaseId;
    name: string;
    engine: string;
    workspaces: boolean;
  }[];
  api_keys: Pick<ApiKey, "id" | "name" | "masked_key" | "created_at">[];
};

export type RdeConnectionTicket = {
  ticket: string;
  site_url: string;
  expires_in: number;
};

const rdeApi = EnterpriseApi.injectEndpoints({
  endpoints: (builder) => ({
    getRdeConnectionSummary: builder.query<RdeConnectionSummary, void>({
      query: () => "/api/ee/rde/summary",
      providesTags: [tag("session-properties"), listTag("api-key")],
    }),
    createRdeConnectionTicket: builder.mutation<
      RdeConnectionTicket,
      { public_key: string; code_challenge: string; state: string }
    >({
      query: (body) => ({ method: "POST", url: "/api/ee/rde/ticket", body }),
    }),
  }),
});

export const {
  useGetRdeConnectionSummaryQuery,
  useCreateRdeConnectionTicketMutation,
} = rdeApi;
