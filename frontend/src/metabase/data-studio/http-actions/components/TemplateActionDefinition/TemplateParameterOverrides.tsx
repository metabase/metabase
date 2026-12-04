import { t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import {
  Card,
  Code,
  Group,
  MultiSelect,
  Stack,
  Switch,
  Text,
} from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";
import type {
  HttpActionParameter,
  HttpActionProviderParameter,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { PARAMETERS_KEY } from "../../hooks/use-http-provider-action-draft";
import { SHORT_INPUT_WIDTH } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";
import {
  type HttpParameterLimitField,
  HttpParameterLimitInputs,
  type HttpParameterLimits,
  HttpParameterValueInput,
  getParameterLimits,
} from "../HttpParameterInputs";
import { getParameterTypeLabel } from "../HttpParametersEditor";

/** The fields of an override that show their own errors; the parameter lists its other errors below them. */
const FIELDS_WITH_ERRORS = [
  "default",
  "min",
  "max",
  "max_length",
  "values",
] as const;

type FieldWithError = (typeof FIELDS_WITH_ERRORS)[number];
type GetFieldError = (field: FieldWithError) => string | undefined;
type OverrideChanges = Partial<HttpActionProviderParameter>;

type TemplateParameterOverridesProps = {
  parameters: HttpActionParameter[];
  overrides: Record<string, HttpActionProviderParameter> | undefined;
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (slug: string, changes: OverrideChanges) => void;
};

export function TemplateParameterOverrides({
  parameters,
  overrides = {},
  errors,
  readOnly,
  onChange,
}: TemplateParameterOverridesProps) {
  return (
    <TitleSection
      label={t`Parameters`}
      withCard={false}
      asRegion
      description={t`What the app sends when it runs the action. The action can only narrow the template's parameters: tighten a limit, keep some of the values, require one, or hide one with a default, which fixes its value.`}
    >
      {parameters.length > 0 ? (
        <Stack gap="md">
          {parameters.map((parameter) => (
            <TemplateParameterOverride
              key={parameter.slug}
              parameter={parameter}
              override={overrides[parameter.slug] ?? {}}
              errors={errors}
              errorKey={`${PARAMETERS_KEY}.${parameter.slug}`}
              readOnly={readOnly}
              onChange={(changes) => onChange(parameter.slug, changes)}
            />
          ))}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`The template has no parameters.`}</Text>
      )}
    </TitleSection>
  );
}

type TemplateParameterOverrideProps = {
  parameter: HttpActionParameter;
  override: HttpActionProviderParameter;
  errors: HttpActionErrors;
  /** The key of the parameter among `errors`: `http_action_provider.parameters.slug`. */
  errorKey: string;
  readOnly: boolean;
  onChange: (changes: OverrideChanges) => void;
};

function TemplateParameterOverride({
  parameter,
  override,
  errors,
  errorKey,
  readOnly,
  onChange,
}: TemplateParameterOverrideProps) {
  const label = parameter.name ?? titleize(parameter.slug);
  const templateLimits = getParameterLimits(parameter);
  const getFieldError: GetFieldError = (field) =>
    errors[`${errorKey}.${field}`];
  const fieldErrorKeys = FIELDS_WITH_ERRORS.map(
    (field) => `${errorKey}.${field}`,
  );
  const otherErrors = _.omit(errors, (_message, key) =>
    fieldErrorKeys.includes(key),
  );

  return (
    <Card withBorder component="section" aria-label={label}>
      <Stack gap="md">
        <Stack gap="xs">
          <Group gap="sm">
            <Text fw="bold">{label}</Text>
            <Code>{`{{params.${parameter.slug}}}`}</Code>
            <Text c="text-secondary">
              {getParameterTypeLabel(parameter.type)}
            </Text>
          </Group>
          {parameter.description && (
            <Text c="text-secondary">{parameter.description}</Text>
          )}
        </Stack>
        <Group gap="xl">
          <Switch
            label={t`Required`}
            checked={override.required ?? parameter.required ?? false}
            disabled={readOnly || parameter.required === true}
            onChange={(event) =>
              onChange({
                required: event.currentTarget.checked ? true : undefined,
              })
            }
          />
          <Switch
            label={t`Hidden`}
            checked={override.hidden ?? parameter.hidden ?? false}
            disabled={readOnly || parameter.hidden === true}
            onChange={(event) =>
              onChange({
                hidden: event.currentTarget.checked ? true : undefined,
              })
            }
          />
        </Group>
        <Group gap="md" align="flex-start">
          <HttpParameterValueInput
            type={parameter.type}
            values={
              parameter.type === "enum"
                ? (override.values ?? parameter.values)
                : undefined
            }
            value={override.default}
            label={t`Default`}
            placeholder={
              parameter.default !== undefined
                ? String(parameter.default)
                : t`No default`
            }
            error={getFieldError("default")}
            disabled={readOnly}
            isInline
            onChange={(value) => onChange({ default: value })}
          />
          <HttpParameterLimitInputs
            type={parameter.type}
            limits={override}
            placeholders={getLimitPlaceholders(templateLimits)}
            maxLengthDescription={
              templateLimits.max_length !== undefined
                ? t`Without one, the template's ${templateLimits.max_length}.`
                : undefined
            }
            getFieldError={getFieldError}
            disabled={readOnly}
            isInline
            onChange={onChange}
          />
          {parameter.type === "enum" && (
            <MultiSelect
              w={SHORT_INPUT_WIDTH}
              label={t`Values`}
              error={getFieldError("values")}
              placeholder={t`All of the template's`}
              data={parameter.values}
              value={override.values ?? []}
              disabled={readOnly}
              onChange={(values) =>
                onChange({ values: values.length > 0 ? values : undefined })
              }
            />
          )}
        </Group>
        <HttpActionErrorList
          messages={getErrorMessages(otherErrors, errorKey)}
        />
      </Stack>
    </Card>
  );
}

/** The template's own limits, which an empty input of the action's leaves as they are. */
function getLimitPlaceholders({
  min,
  max,
  max_length,
}: HttpParameterLimits): Partial<Record<HttpParameterLimitField, string>> {
  return {
    ...(min !== undefined ? { min: String(min) } : {}),
    ...(max !== undefined ? { max: String(max) } : {}),
    ...(max_length !== undefined ? { max_length: String(max_length) } : {}),
  };
}
