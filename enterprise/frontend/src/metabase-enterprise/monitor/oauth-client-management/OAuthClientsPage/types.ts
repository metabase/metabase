import type {
  OAuthClientSortColumn,
  OAuthClientStatus,
  SortDirection,
} from "metabase-types/api";

export type OAuthClientsTab = OAuthClientStatus;

export type OAuthClientsUrlState = {
  page: number;
  query: string;
  tab: OAuthClientsTab;
  sort_column: OAuthClientSortColumn;
  sort_direction: SortDirection;
};
