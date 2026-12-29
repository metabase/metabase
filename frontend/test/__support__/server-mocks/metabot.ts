import fetchMock, {
  type RouteResponse,
  type UserRouteConfig,
} from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import type { MetabotConversationDetail } from "metabase/metabot/api";
import type {
  MetabotAgentChainOfThoughtMessage,
  MetabotAgentDataPartMessage,
  MetabotAgentTextChatMessage,
  MetabotDebugToolCallMessage,
  MetabotMessage,
} from "metabase/metabot/state/types";
import type { ParentedMessage } from "metabase/metabot/utils/message-tree";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type {
  ExtractSourcesResponse,
  GenerateCustomExpressionResponse,
  LlmConnectionModels,
  LlmProviderConnection,
  LlmProviderType,
  McpToolPermissionsResponse,
  MetabotConversation,
  MetabotConversationTitleResponse,
  MetabotGroupLimit,
  MetabotGroupPermission,
  MetabotId,
  MetabotInfo,
  MetabotInstanceLimit,
  MetabotTenantLimit,
  MetabotTenantSettings,
  MetabotToolInfo,
  PurchaseCloudAddOnRequest,
  RegenerateSuggestedMetabotPromptsResponse,
  SuggestedMetabotPrompt,
  SuggestedMetabotPromptsResponse,
  UserMetabotPermissionsResponse,
} from "metabase-types/api";
import { createMockDatabase, createMockTable } from "metabase-types/api/mocks";
import { createMockLlmProviderConnection } from "metabase-types/api/mocks/llm";
import { createMockUserMetabotPermissions } from "metabase-types/api/mocks/metabot";

const METABASE_MANAGED_AI_PRODUCT_TYPE: PurchaseCloudAddOnRequest["product_type"] =
  "metabase-ai-managed";
const METABASE_TIERED_AI_PRODUCT_TYPE: PurchaseCloudAddOnRequest["product_type"] =
  "metabase-ai-tiered";
const METABASE_MANAGED_AI_UNIT_MULTIPLIER = 1_000_000;

export function setupMetabotsEndpoints(
  metabots: MetabotInfo[],
  statusCode?: number,
) {
  fetchMock.get(
    "path:/api/metabot/metabot",
    statusCode ? { status: statusCode } : { items: metabots },
  );
  metabots.forEach((metabot) => {
    fetchMock.put(`path:/api/metabot/metabot/${metabot.id}`, (call) => {
      // Unjustified type cast. FIXME
      return { ...metabot, ...JSON.parse(call.options?.body as string) };
    });
  });
}

export function setupListMetabotConversationsEndpoint(
  conversations: MetabotConversation[] = [],
) {
  fetchMock.removeRoute("metabot-conversations-list");
  fetchMock.get(
    "path:/api/metabot/conversations",
    {
      data: conversations,
      total: conversations.length,
      limit: conversations.length,
      offset: 0,
    },
    { name: "metabot-conversations-list" },
  );
}

export function setupGetMetabotConversationTitleEndpoint(
  response: MetabotConversationTitleResponse,
) {
  fetchMock.removeRoute("metabot-conversation-title");
  fetchMock.get(
    "express:/api/metabot/conversations/:conversationId/title",
    response,
    { name: "metabot-conversation-title" },
  );
}

let messageCount = 0;

export function createMockMetabotMessage(
  opts?: Partial<MetabotMessage>,
): MetabotMessage {
  return {
    id: `message-${++messageCount}`,
    role: "agent",
    parts: [],
    status: { type: "done" },
    ...opts,
  };
}

export function createMockMetabotTextMessage(
  role: "user" | "agent",
  text: string,
  opts?: Partial<MetabotMessage>,
): MetabotMessage {
  const message = createMockMetabotMessage({ role, ...opts });
  return {
    ...message,
    parts: [{ id: `${message.id}-text`, role, type: "text", message: text }],
  };
}

let partCount = 0;

export function createMockParentedMessage(
  id: string,
  parentMessageId: string | null,
  opts?: Partial<Omit<MetabotMessage, "id">>,
): ParentedMessage {
  return {
    ...createMockMetabotMessage({ ...opts, id }),
    parent_message_id: parentMessageId,
  };
}

export function createMockMetabotTextPart(
  opts?: Partial<MetabotAgentTextChatMessage>,
): MetabotAgentTextChatMessage {
  return {
    id: `part-${++partCount}`,
    role: "agent",
    type: "text",
    message: "answer",
    ...opts,
  };
}

export function createMockMetabotToolCallPart(
  opts?: Partial<MetabotDebugToolCallMessage>,
): MetabotDebugToolCallMessage {
  return {
    id: `part-${++partCount}`,
    role: "agent",
    type: "tool_call",
    name: "search",
    status: "ended",
    ...opts,
  };
}

export function createMockMetabotChainOfThoughtPart(
  opts?: Partial<MetabotAgentChainOfThoughtMessage>,
): MetabotAgentChainOfThoughtMessage {
  return {
    id: `part-${++partCount}`,
    role: "agent",
    type: "chain_of_thought",
    steps: [],
    finished: true,
    ...opts,
  };
}

export function createMockMetabotGeneratedCardPart({
  databaseId = 1,
  tableId = 2,
  ...opts
}: Partial<MetabotAgentDataPartMessage> & {
  databaseId?: number;
  tableId?: number;
} = {}): MetabotAgentDataPartMessage {
  return {
    id: `part-${++partCount}`,
    role: "agent",
    type: "data_part",
    part: {
      type: "data-generated_entity",
      data: {
        type: "card",
        id: "card-1",
        title: "Orders",
        query: {
          id: "query-1",
          query: Lib.toJsQuery(
            Lib.createTestQuery(
              createMetadataProvider({
                databaseId,
                metadata: createMockMetadata({
                  databases: [
                    createMockDatabase({
                      id: databaseId,
                      tables: [
                        createMockTable({ id: tableId, db_id: databaseId }),
                      ],
                    }),
                  ],
                }),
              }),
              { stages: [{ source: { type: "table", id: tableId } }] },
            ),
          ),
        },
      },
    },
    ...opts,
  };
}

export function createMockMetabotConversationDetail(
  opts?: Partial<MetabotConversationDetail>,
): MetabotConversationDetail {
  return {
    conversation_id: "00000000-0000-0000-0000-000000000000",
    created_at: new Date().toISOString(),
    title: null,
    user_id: 1,
    forked_from_conversation_id: null,
    state: {},
    messages: [],
    ...opts,
  };
}

export function setupGetMetabotConversationEndpoint(
  detail: MetabotConversationDetail,
) {
  const routeName = `metabot-conversation-detail-${detail.conversation_id}`;
  fetchMock.removeRoute(routeName);
  fetchMock.get(
    `path:/api/metabot/conversations/${detail.conversation_id}`,
    detail,
    { name: routeName },
  );
}

export function setupGetMetabotConversationEndpointError(
  conversationId: string,
  status = 500,
) {
  const routeName = `metabot-conversation-detail-${conversationId}`;
  fetchMock.removeRoute(routeName);
  fetchMock.get(
    `path:/api/metabot/conversations/${conversationId}`,
    { status },
    { name: routeName },
  );
}

export function setupMetabotPromptSuggestionsEndpointError(
  metabotId: MetabotId,
) {
  fetchMock.get(`path:/api/metabot/metabot/${metabotId}/prompt-suggestions`, {
    status: 500,
  });
}

/** Mocks the prompt suggestions the chat samples for its empty state. */
export function setupMetabotSamplePromptSuggestionsEndpoint(
  metabotEntityId: MetabotInfo["entity_id"],
  prompts: SuggestedMetabotPromptsResponse["prompts"] = [],
) {
  fetchMock.get(
    `path:/api/metabot/metabot/${metabotEntityId}/prompt-suggestions`,
    { prompts, limit: prompts.length, offset: 0, total: prompts.length },
  );
}

export function setupMetabotAddEntitiesEndpoint(metabotId: MetabotId) {
  fetchMock.put(`path:/api/metabot/metabot/${metabotId}/entities`, {
    status: 204,
  });
}

type SuggestionsEndpointOptions = {
  metabotId: MetabotId;
  prompts: SuggestedMetabotPromptsResponse["prompts"];
  paginationContext: {
    offset: number;
    limit: number;
    total: number;
  };
  delay?: UserRouteConfig["delay"];
};

export function setupMetabotPromptSuggestionsEndpoint({
  metabotId,
  prompts,
  paginationContext,
  delay,
}: SuggestionsEndpointOptions) {
  const { total, limit, offset } = paginationContext;

  const page = prompts.slice(offset, offset + limit);
  const body = { prompts: page, limit, offset, total };
  fetchMock.removeRoute(`metabot-${metabotId}-prompt-suggestions-get`);
  fetchMock.get({
    url: `path:/api/metabot/metabot/${metabotId}/prompt-suggestions`,
    query: { limit, offset },
    response: {
      status: 200,
      body,
    },
    name: `metabot-${metabotId}-prompt-suggestions-get`,
    delay,
  });

  return {
    ...paginationContext,
    offset: limit + offset,
  };
}

export function setupRemoveMetabotPromptSuggestionEndpoint(
  metabotId: MetabotId,
  promptId: SuggestedMetabotPrompt["id"],
) {
  fetchMock.delete(
    `path:/api/metabot/metabot/${metabotId}/prompt-suggestions/${promptId}`,
    { status: 202 },
  );
}

export function setupRegenerateMetabotPromptSuggestionsEndpoint(
  metabotId: MetabotId,
  options?: UserRouteConfig,
  body: RegenerateSuggestedMetabotPromptsResponse = {
    status: "generated",
    prompt_count: 1,
  },
) {
  fetchMock.post(
    `path:/api/metabot/metabot/${metabotId}/prompt-suggestions/regenerate`,
    { status: 200, body },
    options,
  );
}

const SLACK_SETTINGS_ROUTE_NAME = "metabot-slack-settings";

export function setupMetabotSlackSettingsEndpoint() {
  fetchMock.removeRoute(SLACK_SETTINGS_ROUTE_NAME);
  fetchMock.put(
    "path:/api/metabot/slack/settings",
    { ok: true },
    {
      name: SLACK_SETTINGS_ROUTE_NAME,
    },
  );
}

export function setupMetabotSlackSettingsEndpointWithError(
  status: number,
  body: string,
) {
  fetchMock.removeRoute(SLACK_SETTINGS_ROUTE_NAME);
  fetchMock.put(
    "path:/api/metabot/slack/settings",
    { status, body },
    {
      name: SLACK_SETTINGS_ROUTE_NAME,
    },
  );
}

/**
 * Answers `POST /api/metabot/source-feedback` with 204.
 */
export function setupMetabotSourceFeedbackEndpoint() {
  fetchMock.post("path:/api/metabot/source-feedback", 204);
}

/**
 * Answers `POST /api/llm/extract-sources` with `response`.
 */
export function setupExtractSourcesEndpoint(
  response: ExtractSourcesResponse,
  { delay }: { delay?: number } = {},
) {
  fetchMock.post("path:/api/llm/extract-sources", response, { delay });
}

const LLM_PROVIDER_TYPES_ROUTE_NAME = "llm-provider-types";

export function setupLlmProviderTypesEndpoint(
  providerTypes: LlmProviderType[] = [],
) {
  fetchMock.removeRoute(LLM_PROVIDER_TYPES_ROUTE_NAME);
  fetchMock.get("path:/api/llm/provider-types", providerTypes, {
    name: LLM_PROVIDER_TYPES_ROUTE_NAME,
  });
}

const LLM_PROVIDERS_ROUTE_NAME = "llm-providers";

export function setupLlmProvidersEndpoint(
  connections: LlmProviderConnection[] = [],
) {
  fetchMock.removeRoute(LLM_PROVIDERS_ROUTE_NAME);
  fetchMock.get("path:/api/llm/providers", connections, {
    name: LLM_PROVIDERS_ROUTE_NAME,
  });
}

const LLM_MODELS_ROUTE_NAME = "llm-models";

export function setupLlmModelsEndpoint(
  connections: LlmConnectionModels[] = [],
) {
  fetchMock.removeRoute(LLM_MODELS_ROUTE_NAME);
  fetchMock.get("path:/api/llm/models", connections, {
    name: LLM_MODELS_ROUTE_NAME,
  });
}

const CREATE_LLM_PROVIDER_ROUTE_NAME = "create-llm-provider";

export function setupCreateLlmProviderEndpoint(
  connection: LlmProviderConnection = createMockLlmProviderConnection(),
) {
  fetchMock.removeRoute(CREATE_LLM_PROVIDER_ROUTE_NAME);
  fetchMock.post("path:/api/llm/providers", connection, {
    name: CREATE_LLM_PROVIDER_ROUTE_NAME,
  });
}

export function setupCreateLlmProviderEndpointWithError(
  status: number,
  body: string,
) {
  fetchMock.removeRoute(CREATE_LLM_PROVIDER_ROUTE_NAME);
  fetchMock.post(
    "path:/api/llm/providers",
    { status, body },
    { name: CREATE_LLM_PROVIDER_ROUTE_NAME },
  );
}

const UPDATE_LLM_PROVIDER_ROUTE_NAME = "update-llm-provider";

export function setupUpdateLlmProviderEndpoint(
  connection: LlmProviderConnection = createMockLlmProviderConnection(),
) {
  fetchMock.removeRoute(UPDATE_LLM_PROVIDER_ROUTE_NAME);
  fetchMock.put("express:/api/llm/providers/:key", connection, {
    name: UPDATE_LLM_PROVIDER_ROUTE_NAME,
  });
}

const DELETE_LLM_PROVIDER_ROUTE_NAME = "delete-llm-provider";

export function setupDeleteLlmProviderEndpoint() {
  fetchMock.removeRoute(DELETE_LLM_PROVIDER_ROUTE_NAME);
  fetchMock.delete(
    "express:/api/llm/providers/:key",
    { status: 204 },
    { name: DELETE_LLM_PROVIDER_ROUTE_NAME },
  );
}

type SetupMetabaseManagedAiEndpointsOptions = {
  billingPeriodMonths?: number;
  metabasePricePerUnit?: number;
  metabotUsageQuota?: {
    is_locked?: boolean;
    tokens: number | null;
    free_tokens?: number | null;
    updated_at: string | null;
  } | null;
  purchaseCloudAddOnResponse?: RouteResponse;
  removeCloudAddOnResponse?: number | { status: number; body: unknown };
};

export function setupMetabaseManagedAiEndpoints({
  billingPeriodMonths = 1,
  metabasePricePerUnit = 3.75,
  metabotUsageQuota = null,
  purchaseCloudAddOnResponse = 200,
  removeCloudAddOnResponse = 200,
}: SetupMetabaseManagedAiEndpointsOptions = {}) {
  fetchMock.get("path:/api/ee/metabot/usage", {
    is_locked: metabotUsageQuota?.is_locked ?? false,
    tokens: metabotUsageQuota?.tokens ?? null,
    free_tokens: metabotUsageQuota?.free_tokens ?? null,
    updated_at: metabotUsageQuota?.updated_at ?? null,
  });

  fetchMock.get("path:/api/ee/cloud-add-ons/addons", [
    {
      id: 1,
      active: true,
      self_service: true,
      deployment: "cloud",
      billing_period_months: billingPeriodMonths,
      default_base_fee: 0,
      default_included_units: 0,
      default_prepaid_units: 1,
      // The API returns a per-token price; tests pass a per-1M-tokens price.
      default_price_per_unit:
        metabasePricePerUnit / METABASE_MANAGED_AI_UNIT_MULTIPLIER,
      default_total_units: 1,
      description: null,
      is_metered: true,
      // eslint-disable-next-line metabase/no-literal-metabase-strings -- Used for fetch mock only
      name: "Metabase AI",
      product_tiers: [],
      product_type: METABASE_MANAGED_AI_PRODUCT_TYPE,
      // eslint-disable-next-line metabase/no-literal-metabase-strings -- Used for fetch mock only
      short_name: "Metabase AI",
      token_features: [],
      trial_days: null,
    },
  ]);

  fetchMock.post(
    `path:/api/ee/cloud-add-ons/${METABASE_MANAGED_AI_PRODUCT_TYPE}`,
    purchaseCloudAddOnResponse,
  );

  fetchMock.delete(
    `path:/api/ee/cloud-add-ons/${METABASE_MANAGED_AI_PRODUCT_TYPE}`,
    removeCloudAddOnResponse,
  );

  fetchMock.delete(
    `path:/api/ee/cloud-add-ons/${METABASE_TIERED_AI_PRODUCT_TYPE}`,
    removeCloudAddOnResponse,
  );
}

const METABOT_GROUP_PERMISSIONS_ROUTE_NAME = "metabot-group-permissions";

export function setupMetabotGroupPermissionsEndpoint(
  permissions: MetabotGroupPermission[] = [],
  advanced = false,
) {
  fetchMock.removeRoute(METABOT_GROUP_PERMISSIONS_ROUTE_NAME);
  fetchMock.get(
    "path:/api/ee/ai-controls/permissions",
    { permissions, advanced },
    { name: METABOT_GROUP_PERMISSIONS_ROUTE_NAME },
  );
}

const UPDATE_METABOT_GROUP_PERMISSIONS_ROUTE_NAME =
  "update-metabot-group-permissions";

export function setupUpdateMetabotGroupPermissionsEndpoint() {
  fetchMock.removeRoute(UPDATE_METABOT_GROUP_PERMISSIONS_ROUTE_NAME);
  fetchMock.put("path:/api/ee/ai-controls/permissions", 200, {
    name: UPDATE_METABOT_GROUP_PERMISSIONS_ROUTE_NAME,
  });
}

const MCP_TOOL_PERMISSIONS_ROUTE_NAME = "mcp-tool-permissions";

export function setupMcpToolPermissionsEndpoint(
  response: McpToolPermissionsResponse,
) {
  fetchMock.removeRoute(MCP_TOOL_PERMISSIONS_ROUTE_NAME);
  fetchMock.get("path:/api/ee/ai-controls/mcp-permissions", response, {
    name: MCP_TOOL_PERMISSIONS_ROUTE_NAME,
  });
}

const UPDATE_MCP_TOOL_PERMISSIONS_ROUTE_NAME = "update-mcp-tool-permissions";

/**
 * Replaces the route of an earlier call. A promise holds the answer until the
 * test resolves it.
 */
export function setupUpdateMcpToolPermissionsEndpoint(
  response: McpToolPermissionsResponse | Promise<McpToolPermissionsResponse>,
) {
  fetchMock.removeRoute(UPDATE_MCP_TOOL_PERMISSIONS_ROUTE_NAME);
  fetchMock.put("path:/api/ee/ai-controls/mcp-permissions", response, {
    name: UPDATE_MCP_TOOL_PERMISSIONS_ROUTE_NAME,
  });
}

/** Replaces the route of `setupUpdateMcpToolPermissionsEndpoint`. */
export function setupUpdateMcpToolPermissionsEndpointWithError({
  status = 500,
}: { status?: number } = {}) {
  fetchMock.removeRoute(UPDATE_MCP_TOOL_PERMISSIONS_ROUTE_NAME);
  fetchMock.put(
    "path:/api/ee/ai-controls/mcp-permissions",
    { status, body: {} },
    { name: UPDATE_MCP_TOOL_PERMISSIONS_ROUTE_NAME },
  );
}

const ENABLE_ADVANCED_MCP_TOOL_PERMISSIONS_ROUTE_NAME =
  "enable-advanced-mcp-tool-permissions";

export function setupEnableAdvancedMcpToolPermissionsEndpoint(
  response: McpToolPermissionsResponse,
) {
  fetchMock.removeRoute(ENABLE_ADVANCED_MCP_TOOL_PERMISSIONS_ROUTE_NAME);
  fetchMock.post(
    "path:/api/ee/ai-controls/mcp-permissions/advanced",
    response,
    {
      name: ENABLE_ADVANCED_MCP_TOOL_PERMISSIONS_ROUTE_NAME,
    },
  );
}

const DISABLE_ADVANCED_MCP_TOOL_PERMISSIONS_ROUTE_NAME =
  "disable-advanced-mcp-tool-permissions";

export function setupDisableAdvancedMcpToolPermissionsEndpoint(
  response: McpToolPermissionsResponse,
) {
  fetchMock.removeRoute(DISABLE_ADVANCED_MCP_TOOL_PERMISSIONS_ROUTE_NAME);
  fetchMock.delete(
    "path:/api/ee/ai-controls/mcp-permissions/advanced",
    response,
    { name: DISABLE_ADVANCED_MCP_TOOL_PERMISSIONS_ROUTE_NAME },
  );
}

const AI_CONTROLS_INSTANCE_LIMIT_ROUTE_NAME = "ai-controls-instance-limit";

export function setupAIControlsInstanceLimitEndpoint(
  response: MetabotInstanceLimit = { max_usage: null },
) {
  fetchMock.removeRoute(AI_CONTROLS_INSTANCE_LIMIT_ROUTE_NAME);
  fetchMock.get("path:/api/ee/ai-controls/usage/instance", response, {
    name: AI_CONTROLS_INSTANCE_LIMIT_ROUTE_NAME,
  });
}

export function setupUpdateAIControlsInstanceLimitEndpoint() {
  fetchMock.put("path:/api/ee/ai-controls/usage/instance", 200);
}

const AI_CONTROLS_GROUP_LIMITS_ROUTE_NAME = "ai-controls-group-limits";

export function setupAIControlsGroupLimitsEndpoint(
  response: MetabotGroupLimit[] = [],
) {
  fetchMock.removeRoute(AI_CONTROLS_GROUP_LIMITS_ROUTE_NAME);
  fetchMock.get("path:/api/ee/ai-controls/usage/group", response, {
    name: AI_CONTROLS_GROUP_LIMITS_ROUTE_NAME,
  });
}

export function setupUpdateAIControlsGroupLimitEndpoint() {
  fetchMock.put("express:/api/ee/ai-controls/usage/group/:id", 200);
}

const AI_CONTROLS_TENANT_LIMITS_ROUTE_NAME = "ai-controls-tenant-limits";

export function setupAIControlsTenantLimitsEndpoint(
  response: MetabotTenantLimit[] = [],
) {
  fetchMock.removeRoute(AI_CONTROLS_TENANT_LIMITS_ROUTE_NAME);
  fetchMock.get("path:/api/ee/ai-controls/usage/tenant", response, {
    name: AI_CONTROLS_TENANT_LIMITS_ROUTE_NAME,
  });
}

export function setupUpdateAIControlsTenantLimitEndpoint() {
  fetchMock.put("express:/api/ee/ai-controls/usage/tenant/:id", 200);
}

const AI_CONTROLS_TENANT_SETTINGS_ROUTE_NAME = "ai-controls-tenant-settings";

/**
 * Replaces the route of an earlier call. A number is the status of a failure. A promise holds the answer until the
 * test resolves it.
 */
export function setupAIControlsTenantSettingsEndpoint(
  response:
    | MetabotTenantSettings[]
    | number
    | Promise<MetabotTenantSettings[]> = [],
) {
  fetchMock.removeRoute(AI_CONTROLS_TENANT_SETTINGS_ROUTE_NAME);
  fetchMock.get("path:/api/ee/ai-controls/tenant-settings", response, {
    name: AI_CONTROLS_TENANT_SETTINGS_ROUTE_NAME,
  });
}

const AI_CONTROLS_TENANT_TOOLS_ROUTE_NAME = "ai-controls-tenant-tools";

/** Replaces the route of an earlier call. A number is the status of a failure. */
export function setupAIControlsTenantToolsEndpoint(
  response: MetabotToolInfo[] | number = [],
) {
  fetchMock.removeRoute(AI_CONTROLS_TENANT_TOOLS_ROUTE_NAME);
  fetchMock.get("path:/api/ee/ai-controls/tenant-settings/tools", response, {
    name: AI_CONTROLS_TENANT_TOOLS_ROUTE_NAME,
  });
}

const UPDATE_AI_CONTROLS_TENANT_SETTINGS_ROUTE_NAME =
  "update-ai-controls-tenant-settings";

/** Replaces the route of an earlier call. A promise holds the answer until the test resolves it. */
export function setupUpdateAIControlsTenantSettingsEndpoint(
  response: RouteResponse,
) {
  fetchMock.removeRoute(UPDATE_AI_CONTROLS_TENANT_SETTINGS_ROUTE_NAME);
  fetchMock.put("express:/api/ee/ai-controls/tenant-settings/:id", response, {
    name: UPDATE_AI_CONTROLS_TENANT_SETTINGS_ROUTE_NAME,
  });
}

const USER_METABOT_PERMISSIONS_ROUTE_NAME = "metabot-user-permissions";

export function setupUserMetabotPermissionsEndpoint(
  response?: UserMetabotPermissionsResponse,
) {
  fetchMock.removeRoute(USER_METABOT_PERMISSIONS_ROUTE_NAME);
  fetchMock.get(
    "path:/api/metabot/permissions/user-permissions",
    response ?? createMockUserMetabotPermissions(),
    { name: USER_METABOT_PERMISSIONS_ROUTE_NAME },
  );
}

const GENERATE_CUSTOM_EXPRESSION_ROUTE_NAME =
  "metabot-generate-custom-expression";

export function setupGenerateCustomExpressionEndpoint(
  response: RouteResponse = {
    expression: "Average([Total])",
    name: "Average total",
  } satisfies GenerateCustomExpressionResponse,
) {
  fetchMock.removeRoute(GENERATE_CUSTOM_EXPRESSION_ROUTE_NAME);
  fetchMock.post("path:/api/metabot/custom-expression/generate", response, {
    name: GENERATE_CUSTOM_EXPRESSION_ROUTE_NAME,
  });
}
