import { t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Stack, Text } from "metabase/ui";
import type {
  ActionProviderTemplate,
  HttpActionProviderConfigValue,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import {
  CONFIG_KEY,
  type HttpProviderConfigDraftValue,
} from "../../hooks/use-http-provider-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { HttpParameterValueInput } from "../HttpParameterInputs";

type ConfigEntry = NonNullable<ActionProviderTemplate["config"]>[number];

type TemplateConfigSectionProps = {
  entries: ConfigEntry[];
  config: Record<string, HttpActionProviderConfigValue> | undefined;
  /** The variables of this instance, which `{{env.*}}` placeholders complete to. */
  envNames: string[];
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (slug: string, value: HttpProviderConfigDraftValue) => void;
};

export function TemplateConfigSection({
  entries,
  config = {},
  envNames,
  errors,
  readOnly,
  onChange,
}: TemplateConfigSectionProps) {
  const entryKeys = entries.map(({ slug }) => getConfigKey(slug));
  const sectionErrors = _.omit(errors, (_message, key) =>
    entryKeys.includes(key),
  );
  const placeholderOptions = envNames.map((name) => `env.${name}`);

  return (
    <TitleSection
      label={t`Config`}
      withCard={false}
      asRegion
      description={t`Fixed when the action is defined. A text entry can use a variable, as {{env.name}}; a date or a number can't.`}
    >
      {entries.length > 0 ? (
        <Stack gap="md">
          {entries.map((entry) => (
            <HttpParameterValueInput
              key={entry.slug}
              type={entry.type}
              values={entry.type === "enum" ? entry.values : undefined}
              value={config[entry.slug]}
              label={entry.name}
              description={entry.description ?? undefined}
              placeholder={
                entry.default !== undefined ? String(entry.default) : undefined
              }
              required={entry.required}
              error={errors[getConfigKey(entry.slug)]}
              disabled={readOnly}
              placeholderOptions={placeholderOptions}
              onChange={(value) => onChange(entry.slug, value)}
            />
          ))}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`This template has no config.`}</Text>
      )}
      <HttpActionErrorList
        messages={getErrorMessages(sectionErrors, CONFIG_KEY)}
      />
    </TitleSection>
  );
}

function getConfigKey(slug: string) {
  return `${CONFIG_KEY}.${slug}`;
}
