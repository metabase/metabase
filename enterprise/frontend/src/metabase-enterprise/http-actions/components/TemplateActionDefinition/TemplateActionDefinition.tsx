import type { ReactNode } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Button, Group, Stack, Text } from "metabase/ui";
import { useListHttpRequestEnvsQuery } from "metabase-enterprise/api";
import type {
  ActionProvider,
  ActionProviderTemplate,
  HttpActionProviderDefinition,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getErrorMessages,
  isErrorKeyIn,
} from "../../hooks/use-http-action-draft";
import {
  CACHE_KEY,
  type HttpProviderActionResolution,
  TEMPLATE_KEY,
  setBinding,
  setConfigValue,
  updateParameterOverride,
} from "../../hooks/use-http-provider-action-draft";
import { getEffectiveFailureWhen } from "../../utils";
import { FailureConditionSummary } from "../HttpResponseEditor";

import { ResolvedRequestSection } from "./ResolvedRequestSection";
import { TemplateCacheSection } from "./TemplateCacheSection";
import { TemplateCard } from "./TemplateCard";
import { TemplateConfigSection } from "./TemplateConfigSection";
import { TemplateEnvBindings } from "./TemplateEnvBindings";
import { TemplateParameterOverrides } from "./TemplateParameterOverrides";
import { TemplateSecretBindings } from "./TemplateSecretBindings";
import { isPlacedErrorKey } from "./utils";

type TemplateActionDefinitionProps = {
  provider: ActionProvider;
  template: ActionProviderTemplate;
  definition: HttpActionProviderDefinition;
  resolution: HttpProviderActionResolution;
  /** Why the definition can't be resolved yet. */
  resolveBlocker: string | undefined;
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Shown beside the cache field: what can be done with the saved action's cache. */
  cacheActions?: ReactNode;
  /** Undefined where the action can't be detached: a new action, or one that can't be changed. */
  detach?: {
    /** Why it can't be detached yet. */
    blocker: string | undefined;
    onDetach: () => void;
  };
  onChange: (definition: HttpActionProviderDefinition) => void;
};

/** The definition of an action of type `http_action_provider`: its template, config, bindings and narrowing. */
export function TemplateActionDefinition({
  provider,
  template,
  definition,
  resolution,
  resolveBlocker,
  errors,
  readOnly,
  cacheActions,
  detach,
  onChange,
}: TemplateActionDefinitionProps) {
  const { data: envs } = useListHttpRequestEnvsQuery();
  const failureWhen = getEffectiveFailureWhen(
    template.request.body?.type,
    template.response.failure_when,
  );
  const templateCache = template.response.cache;
  // the cache row shows its errors, and a template without one has no row to show them
  const isShownErrorKey = (key: string) =>
    isPlacedErrorKey(key) ||
    (templateCache !== undefined && isErrorKeyIn(key, CACHE_KEY));
  const unplacedErrorMessages = Object.entries(errors).flatMap(
    ([key, message]) =>
      message !== undefined && key !== "name" && !isShownErrorKey(key)
        ? [message]
        : [],
  );

  return (
    <Stack gap="2.5rem" data-testid="template-action-definition">
      <TemplateCard
        provider={provider}
        template={template}
        errorMessages={getErrorMessages(errors, TEMPLATE_KEY)}
      />
      <TemplateConfigSection
        entries={template.config ?? []}
        config={definition.config}
        envNames={(envs ?? []).map(({ name }) => name)}
        errors={errors}
        readOnly={readOnly}
        onChange={(slug, value) =>
          onChange(setConfigValue(definition, slug, value))
        }
      />
      <TemplateSecretBindings
        slots={provider.secrets ?? []}
        definition={definition}
        errors={errors}
        readOnly={readOnly}
        onChange={(slot, name) =>
          onChange(setBinding(definition, "secrets", slot, name))
        }
      />
      <TemplateEnvBindings
        slots={provider.env ?? []}
        definition={definition}
        errors={errors}
        readOnly={readOnly}
        onChange={(slot, name) =>
          onChange(setBinding(definition, "env", slot, name))
        }
      />
      <TemplateParameterOverrides
        parameters={template.parameters ?? []}
        overrides={definition.parameters}
        errors={errors}
        readOnly={readOnly}
        onChange={(slug, changes) =>
          onChange(updateParameterOverride(definition, slug, changes))
        }
      />
      <ResolvedRequestSection
        resolution={resolution}
        blocker={resolveBlocker}
        errorMessages={unplacedErrorMessages}
        isDetachable={detach !== undefined}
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
        <TemplateCacheSection
          templateCache={templateCache}
          cache={definition.cache}
          errors={errors}
          readOnly={readOnly}
          cacheActions={cacheActions}
          onChange={(cache) => onChange({ ...definition, cache })}
        />
      )}
      {detach !== undefined && (
        <TitleSection
          label={t`Detach`}
          withCard={false}
          description={t`Turn the action into an HTTP request with the resolved request, to edit all of it. It no longer gets fixes to the template.`}
        >
          <Group gap="md">
            <Button
              disabled={detach.blocker !== undefined}
              onClick={detach.onDetach}
            >
              {t`Detach to HTTP request`}
            </Button>
            {detach.blocker !== undefined && (
              <Text c="text-secondary">{detach.blocker}</Text>
            )}
          </Group>
        </TitleSection>
      )}
    </Stack>
  );
}
