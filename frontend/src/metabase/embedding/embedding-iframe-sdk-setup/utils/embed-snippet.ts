import { match } from "ts-pattern";
import _ from "underscore";

import { SIGNED_EMBED_TOKEN_PLACEHOLDER } from "metabase/embedding/constants";
import { buildEmbedAttributes } from "metabase/embedding/embedding-iframe-sdk-setup/utils/build-embed-attributes";
import {
  ALLOWED_EMBED_SETTING_KEYS_MAP,
  ALLOWED_GUEST_EMBED_SETTING_KEYS_MAP,
} from "metabase/embedding/embedding-iframe-sdk/constants";
import type { SdkIframeEmbedSetupExperience } from "metabase/embedding/types";

import type { SdkIframeEmbedSetupSettings } from "../types";

import { filterEmptySettings } from "./filter-empty-settings";
import { isQuestionOrDashboardSettings } from "./is-question-or-dashboard-settings";

export function getEmbedSnippet({
  settings,
  instanceUrl,
  experience,
}: {
  settings: SdkIframeEmbedSetupSettings;
  instanceUrl: string;
  experience: SdkIframeEmbedSetupExperience;
}): string {
  // eslint-disable-next-line metabase/no-literal-metabase-strings -- This string only shows for admins.
  return `<script defer src="${instanceUrl}/app/embed.js"></script>
<script>
function defineMetabaseConfig(config) {
  window.metabaseConfig = config;
}
</script>

<script>
  defineMetabaseConfig({
    ${getMetabaseConfigSnippet({
      settings,
      instanceUrl,
    })}
  });
</script>

${getEmbedCustomElementSnippet({
  settings,
  experience,
})}`;
}

export function getEmbedCustomElementSnippet({
  settings,
  experience,
}: {
  settings: SdkIframeEmbedSetupSettings;
  experience: SdkIframeEmbedSetupExperience;
}): string {
  const isGuestEmbed = !!settings.isGuest;
  const tokenPlaceholder =
    isGuestEmbed && isQuestionOrDashboardSettings(experience, settings)
      ? SIGNED_EMBED_TOKEN_PLACEHOLDER
      : null;

  const elementName = match(experience)
    .with("dashboard", () => "metabase-dashboard")
    .with("chart", () => "metabase-question")
    .with("exploration", () => "metabase-question")
    .with("browser", () => "metabase-browser")
    .with("metabot", () => "metabase-metabot")
    .with("data-app", () => "metabase-data-app")
    .exhaustive();

  const attributes = buildEmbedAttributes({
    experience,
    settings,
    token: tokenPlaceholder,
    wrapWithQuotes: true,
  });

  const attributesString = Object.entries(attributes)
    .map(([key, value]) => `${key}=${value}`)
    .join(" ");

  const customElementSnippetParts = [
    tokenPlaceholder
      ? `<!--\n${tokenPlaceholder} is a placeholder.\nReplace it with a token that your backend signs with the embedding secret.\n\nFetch the token from your backend and pass it to the '${elementName}' in your code.\n-->`
      : "",
    `<${elementName}${attributesString.trim() ? ` ${attributesString}` : ""}></${elementName}>`,
  ].filter(Boolean);

  return customElementSnippetParts.join("\n");
}

export function getMetabaseConfigSnippet({
  settings,
  instanceUrl,
}: {
  settings: Partial<SdkIframeEmbedSetupSettings>;
  instanceUrl: string;
}): string {
  const isGuestEmbed = !!settings.isGuest;

  const config = _.pick(
    settings,
    isGuestEmbed
      ? ALLOWED_GUEST_EMBED_SETTING_KEYS_MAP.base
      : ALLOWED_EMBED_SETTING_KEYS_MAP.base,
  );

  const cleanedConfig = {
    ..._.omit(config, ["isGuest", "useExistingUserSession"]),

    // data apps does not support theme overrides.
    // each data app already define its theme.
    ...(settings.componentName === "metabase-data-app" && { theme: undefined }),

    // Only include settings below when they are true.
    ...(config.useExistingUserSession ? { useExistingUserSession: true } : {}),
    ...(isGuestEmbed ? { isGuest: true } : {}),

    // Append these settings that can't be controlled by users.
    instanceUrl,
  };

  // filter out empty arrays, strings, objects, null and undefined.
  // this keeps the embed settings readable.
  const filteredConfig = filterEmptySettings(cleanedConfig);

  // format the json settings with proper indentation
  return JSON.stringify(filteredConfig, null, 2)
    .replace(/^{/, "")
    .replace(/}$/, "")
    .split("\n")
    .map((line) => `  ${line}`)
    .join("\n")
    .trim();
}
