import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Card, Group, Icon, Stack, Text } from "metabase/ui";
import { useListHttpRequestEnvsQuery } from "metabase-enterprise/api";
import type {
  ActionProvider,
  ActionProviderTemplate,
  HttpProviderAction,
} from "metabase-types/api";

import { getEffectiveFailureWhen, getProviderIconName } from "../../utils";
import {
  ErrorList,
  type HttpActionFormResolution,
  useFormReadOnly,
} from "../HttpActionForm";
import { FormParameterValueField } from "../HttpParameterInputs";
import { FailureConditionSummary } from "../HttpResponseEditor";

import { ResolvedRequestSection } from "./ResolvedRequestSection";
import { TemplateActionDetachSection } from "./TemplateActionDetach";
import { TemplateBindings } from "./TemplateBindings";
import { TemplateCacheSection } from "./TemplateCacheSection";
import { TemplateParameterOverrides } from "./TemplateParameterOverrides";
import {
  CACHE_KEY,
  CONFIG_KEY,
  DEFINITION_KEY,
  PARAMETERS_KEY,
  TEMPLATE_KEY,
} from "./utils";

type TemplateActionDefinitionProps = {
  provider: ActionProvider;
  template: ActionProviderTemplate;
  /** The saved action; undefined for a new one. */
  action: HttpProviderAction | undefined;
  resolution: HttpActionFormResolution;
  isDirty: boolean;
};

/**
 * The definition of an action of type `http_action_provider`, in the form of its values: its template, config,
 * bindings and narrowing, and the request they resolve to.
 */
export function TemplateActionDefinition({
  provider,
  template,
  action,
  resolution,
  isDirty,
}: TemplateActionDefinitionProps) {
  const readOnly = useFormReadOnly();
  const failureWhen = getEffectiveFailureWhen(
    template.request.body?.type,
    template.response.failure_when,
  );
  const templateCache = template.response.cache;
  const isDetachable = action !== undefined && !readOnly;
  // the cache section shows its errors, and a template without one has no section to show them
  const placedErrorKeys = [
    "name",
    TEMPLATE_KEY,
    CONFIG_KEY,
    `${DEFINITION_KEY}.secrets`,
    `${DEFINITION_KEY}.env`,
    PARAMETERS_KEY,
    ...(templateCache !== undefined ? [CACHE_KEY] : []),
  ];

  return (
    <Stack gap="2.5rem" data-testid="template-action-definition">
      <TitleSection
        label={t`Template`}
        withCard={false}
        asRegion
        description={t`A template that this instance ships defines the request, the parameters and the response.`}
      >
        <Card withBorder>
          <Group gap="md" wrap="nowrap" align="flex-start">
            <Icon name={getProviderIconName(provider)} size={24} />
            <Stack gap="xs">
              <Text c="text-secondary">{provider.name}</Text>
              <Text fw="bold">{template.name}</Text>
              <Text>{template.description}</Text>
            </Stack>
          </Group>
        </Card>
        <ErrorList prefix={TEMPLATE_KEY} />
      </TitleSection>
      <TemplateConfigSection entries={template.config ?? []} />
      <TemplateBindings provider={provider} />
      <TemplateParameterOverrides parameters={template.parameters ?? []} />
      <ResolvedRequestSection
        resolution={resolution}
        placedErrorKeys={placedErrorKeys}
        isDetachable={isDetachable}
      />
      {failureWhen.length > 0 && (
        <TitleSection
          label={t`Failure when`}
          withCard={false}
          asRegion
          description={t`From the template, which the action can't change. A success status still fails when one of these matches.`}
        >
          <FailureConditionSummary conditions={failureWhen} />
        </TitleSection>
      )}
      {templateCache !== undefined && (
        <TemplateCacheSection templateCache={templateCache} action={action} />
      )}
      {isDetachable && (
        <TemplateActionDetachSection
          action={action}
          resolution={resolution}
          isDirty={isDirty}
        />
      )}
    </Stack>
  );
}

type TemplateConfigSectionProps = {
  entries: NonNullable<ActionProviderTemplate["config"]>;
};

function TemplateConfigSection({ entries }: TemplateConfigSectionProps) {
  const { data: envs } = useListHttpRequestEnvsQuery();
  const placeholderOptions = (envs ?? []).map(({ name }) => `env.${name}`);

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
            <FormParameterValueField
              key={entry.slug}
              name={`${CONFIG_KEY}.${entry.slug}`}
              parameter={entry}
              label={entry.name}
              description={entry.description ?? undefined}
              placeholder={
                entry.default !== undefined ? String(entry.default) : undefined
              }
              required={entry.required}
              placeholderOptions={placeholderOptions}
            />
          ))}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`This template has no config.`}</Text>
      )}
      <ErrorList
        prefix={CONFIG_KEY}
        fieldKeys={entries.map(({ slug }) => `${CONFIG_KEY}.${slug}`)}
      />
    </TitleSection>
  );
}
