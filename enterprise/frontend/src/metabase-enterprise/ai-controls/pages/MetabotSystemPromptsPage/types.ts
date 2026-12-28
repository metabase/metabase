import type { MetabotTenantSettings } from "metabase-types/api";

export type TenantPromptColumn = Extract<
  keyof MetabotTenantSettings,
  `${string}_system_prompt`
>;
