export type ApiKeyId = number;

type ApiKeyUser = {
  id: number;
  common_name: string;
};

export type ApiKey = {
  name: string;
  id: ApiKeyId;
  group: {
    id: number;
    name: string;
  };
  creator_id: number;
  masked_key: string;
  created_at: string;
  updated_at: string;
  updated_by: ApiKeyUser;
  paused_at: string | null;
  /** Null also when the pauser was deleted. */
  paused_by: ApiKeyUser | null;
  /** Throttled liveness timestamp, stamped on each authenticated request. Null until first use. */
  last_used_at?: string | null;
};

export type CreateApiKeyRequest = {
  name: string;
  group_id: number;
};

export type CreateApiKeyResponse = {
  unmasked_key: string;
  name: string;
  errors: {
    name: string;
  };
};

export type UpdateApiKeyRequest = {
  id: ApiKeyId;
  group_id: number;
  name: string;
};

export type UpdateApiKeyResponse = void;

export type PauseApiKeyResponse = ApiKey;

export type ResumeApiKeyResponse = ApiKey;

export type PauseAllApiKeysResponse = {
  paused: number;
};

export type RegenerateApiKeyResponse = {
  unmasked_key: string;
};
