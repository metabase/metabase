import type {
  OAuthClient,
  OAuthClientDetail,
  OAuthClientId,
  OAuthClientUser,
} from "metabase-types/api";

export type OAuthClientDetailSidebarProps = {
  clientId: OAuthClientId;
  clientFromPage: OAuthClient | undefined;
  prevClientId: OAuthClientId | undefined;
  nextClientId: OAuthClientId | undefined;
  onNavigate: (clientId: OAuthClientId) => void;
  onClose: () => void;
};

export type ClientDetailsProps = {
  client: OAuthClient;
  detail: OAuthClientDetail | undefined;
  hasDetailError: boolean;
};

export type ClientUsersProps = {
  users: OAuthClientUser[] | undefined;
  error: unknown;
};

export type ClientActivityProps = {
  clientId: OAuthClientId;
};
