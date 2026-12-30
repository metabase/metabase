import { msgid, ngettext, t } from "ttag";

import { isEmbedding } from "metabase/embedding/config";

export const CONTEXT_WINDOW_WARNING_PERCENT = 90;

// The server sends this error code when it judges that a rejected turn did
// not fit the model's context window.
export const CONTEXT_FULL_ERROR_CODE = "ai_provider_context_full";

export const FIXED_METABOT_ENTITY_IDS = {
  DEFAULT: "metabotmetabotmetabot" as const,
  EMBEDDED: "embeddedmetabotmetabo" as const,
};

type MetabotProfile = {
  readonly label: string;
  /**
   * The name of the assistant in a chat with this profile. Without it, the
   * chat shows the `metabot-name` setting.
   */
  readonly name?: string;
};

export const METABOT_PROFILES = {
  internal: {
    get label() {
      return t`Internal`;
    },
  },
  embedding_next: {
    get label() {
      return t`Embedding`;
    },
  },
  explorations: {
    get label() {
      return t`Research`;
    },
  },
  nlq: {
    get label() {
      return t`NLQ`;
    },
  },
  sql: {
    get label() {
      return t`SQL`;
    },
  },
  // deprecated
  slack: {
    get label() {
      return t`Slackbot`;
    },
  },
  slackbot: {
    get label() {
      return t`Slackbot`;
    },
  },
  transforms_codegen: {
    get label() {
      return t`Transforms codegen`;
    },
  },
  "document-generate-content": {
    get label() {
      return t`Documents`;
    },
  },
  doctor: {
    get label() {
      return t`Help Assistant`;
    },
    get name() {
      return t`AI assistant`;
    },
  },
} as const satisfies Record<string, MetabotProfile>;

export type MetabotProfileId = keyof typeof METABOT_PROFILES;

export function isMetabotProfileId(id: string): id is MetabotProfileId {
  return id in METABOT_PROFILES;
}

export function getMetabotProfileLabel(id: MetabotProfileId): string {
  return METABOT_PROFILES[id].label;
}

/**
 * The name of the assistant in a chat with this profile, or `undefined` when
 * the chat shows the `metabot-name` setting. A profile that this frontend does
 * not know has no name.
 */
export function getMetabotProfileName(
  id: string | null | undefined,
): string | undefined {
  if (!id || !isMetabotProfileId(id)) {
    return undefined;
  }
  const profile: MetabotProfile = METABOT_PROFILES[id];
  return profile.name;
}

export function renderMetabotProfileLabel(id: string): string {
  return isMetabotProfileId(id) ? getMetabotProfileLabel(id) : id;
}

export const METABOT_PROFILE_OVERRIDES = {
  DEFAULT: undefined,
  NLQ: "nlq",
  SQL: "sql",
  DOCTOR: "doctor",
} as const satisfies Record<string, MetabotProfileId | undefined>;

export const isHistoryEnabledProfile = (profile: string | undefined) =>
  profile === METABOT_PROFILE_OVERRIDES.DEFAULT ||
  profile === METABOT_PROFILE_OVERRIDES.NLQ ||
  profile === METABOT_PROFILE_OVERRIDES.DOCTOR;

export const resolveMetabotProfileId = (
  profile: MetabotProfileId | undefined,
): MetabotProfileId =>
  profile ?? (isEmbedding() ? "embedding_next" : "internal");

export const METABOT_ERR_MSG = {
  get default() {
    return t`Sorry, I ran into an error. Could you please try that again?`;
  },
  unauthenticated(metabotName: string) {
    return t`${metabotName} could not authenticate your request. Please contact your administrator.`;
  },
  get locked() {
    return t`You've used all of your included AI service tokens. To keep using AI features you can either end your trial early and start your subscription, or stay in the trial and add your own AI provider API key.`;
  },
  get outOfSync() {
    return t`This conversation was updated elsewhere. Please refresh to see the latest messages.`;
  },
  format(msg: string) {
    return t`Sorry, an error occurred: ${msg}. If this persists, please contact your administrator.`;
  },
};

export type ToolMessage = {
  active: (count?: number) => string | undefined;
  done: (count?: number) => string | undefined;
};

export const TOOL_MESSAGES = {
  alerts_and_subscriptions: {
    active: () => t`Reading the alerts and subscriptions`,
    done: () => t`Read the alerts and subscriptions`,
  },
  analyze_chart: {
    active: () => t`Inspecting the visualization`,
    done: () => t`Inspected the visualization`,
  },
  analyze_data: {
    active: () => t`Analyzing the data`,
    done: () => t`Analyzed the data`,
  },
  check_database_connection: {
    active: () => t`Testing the database connection`,
    done: () => t`Tested the database connection`,
  },
  construct_notebook_query: {
    active: () => t`Creating a query`,
    done: () => t`Created a query`,
  },
  database_overview: {
    active: () => t`Reading the databases`,
    done: () => t`Read the databases`,
  },
  database_status: {
    active: () => t`Reading the database status`,
    done: () => t`Read the database status`,
  },
  get_field_values: {
    active: () => t`Retrieving table metadata`,
    done: () => t`Retrieved table metadata`,
  },
  filter_status: {
    active: () => t`Reading the filter settings`,
    done: () => t`Read the filter settings`,
  },
  instance_status: {
    active: () => t`Reading the instance status`,
    done: () => t`Read the instance status`,
  },
  list_available_fields: { active: () => undefined, done: () => undefined },
  load_skill: { active: () => undefined, done: () => undefined },
  notification_channels: {
    active: () => t`Reading the notification setup`,
    done: () => t`Read the notification setup`,
  },
  notification_task_history: {
    active: () => t`Reading the notification history`,
    done: () => t`Read the notification history`,
  },
  permission_status: {
    active: () => t`Reading the permissions`,
    done: () => t`Read the permissions`,
  },
  question_status: {
    active: () => t`Reading the question status`,
    done: () => t`Read the question status`,
  },
  read_doc: {
    active: () => t`Reading the docs`,
    done: () => t`Read the docs`,
  },
  read_logs: {
    active: () => t`Reading the logs`,
    done: () => t`Read the logs`,
  },
  read_resource: {
    active: (count) =>
      count == null
        ? t`Reading resource`
        : ngettext(
            msgid`Reading ${count} resource`,
            `Reading ${count} resources`,
            count,
          ),
    done: (count) =>
      count == null
        ? t`Read resource`
        : ngettext(
            msgid`Read ${count} resource`,
            `Read ${count} resources`,
            count,
          ),
  },
  read_task_logs: {
    active: () => t`Reading the task logs`,
    done: () => t`Read the task logs`,
  },
  run_dashboard_card: {
    active: () => t`Running a dashboard card`,
    done: () => t`Ran a dashboard card`,
  },
  run_query: { active: () => t`Running a query`, done: () => t`Ran a query` },
  save_entity: { active: () => t`Saving`, done: () => t`Saved` },
  search: { active: () => t`Searching`, done: () => t`Searched` },
  search_data_sources: {
    active: () => t`Checking available data sources`,
    done: () => t`Checked available data sources`,
  },
  search_docs: {
    active: () => t`Searching the docs`,
    done: () => t`Searched the docs`,
  },
  search_metabase_documentation: {
    active: () => t`Consulting the docs`,
    done: () => t`Consulted the docs`,
  },
  search_tables: {
    active: () => t`Searching database tables`,
    done: () => t`Searched database tables`,
  },
  settings: {
    active: () => t`Reading the settings`,
    done: () => t`Read the settings`,
  },
  sign_in_status: {
    active: () => t`Reading the sign-in status`,
    done: () => t`Read the sign-in status`,
  },
  task_history: {
    active: () => t`Reading the task history`,
    done: () => t`Read the task history`,
  },
  user_status: {
    active: () => t`Reading the account status`,
    done: () => t`Read the account status`,
  },
  write_transform_python: {
    active: () => t`Writing Python`,
    done: () => t`Wrote Python`,
  },
  write_transform_sql: {
    active: () => t`Writing SQL`,
    done: () => t`Wrote SQL`,
  },
  // Removed tools. The model can still call one it saw in an old
  // conversation, and these labels name that step.
  get_transform_details: {
    active: () => t`Getting transform details`,
    done: () => t`Got transform details`,
  },
  search_transforms: {
    active: () => t`Searching transforms`,
    done: () => t`Searched transforms`,
  },
  todo_read: { active: () => t`Planning`, done: () => t`Planned` },
  todo_write: { active: () => t`Planning`, done: () => t`Planned` },
} satisfies Record<string, ToolMessage>;

// widened view for lookups by dynamic (server-supplied) tool names
const toolMessagesByName: Record<string, ToolMessage | undefined> =
  TOOL_MESSAGES;
export const getToolMessage = (name: string) => toolMessagesByName[name];
