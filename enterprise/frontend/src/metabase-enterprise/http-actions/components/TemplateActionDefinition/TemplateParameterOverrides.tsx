import { c, t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import {
  Button,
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
  HttpParameterListDefaultInput,
  HttpParameterValueInput,
  INLINE_INPUT_WRAPPER_ORDER,
  getParameterLimits,
} from "../HttpParameterInputs";
import { getParameterTypeLabel } from "../HttpParametersEditor";

import {
  type TemplateHints,
  getLimitPlaceholders,
  getLimitSettings,
  getTemplateHints,
  getTemplateListDefaultPlaceholder,
  getTemplateSettings,
} from "./utils";

/** The fields of an override that show their own errors; the parameter lists its other errors below them. */
const FIELDS_WITH_ERRORS = [
  "default",
  "min",
  "max",
  "max_length",
  "values",
  "min_items",
  "max_items",
  "items.min",
  "items.max",
  "items.max_length",
  "items.values",
] as const;

type FieldWithError = (typeof FIELDS_WITH_ERRORS)[number];
type GetFieldError = (
  field: FieldWithError | HttpParameterLimitField,
) => string | undefined;
type GetItemFieldError = (
  field: HttpParameterLimitField | "values",
) => string | undefined;
type OverrideChanges = Partial<HttpActionProviderParameter>;
type HttpActionListParameter = Extract<HttpActionParameter, { type: "list" }>;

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
  const templateHints = getTemplateHints(
    getTemplateSettings(parameter),
    override,
  );
  const getFieldError: GetFieldError = (field) =>
    errors[`${errorKey}.${field}`];
  const getItemFieldError: GetItemFieldError = (field) =>
    errors[`${errorKey}.items.${field}`];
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
            <Text c="text-secondary">{getTypeLabel(parameter)}</Text>
            {!readOnly && !_.isEmpty(override) && (
              <Button
                variant="subtle"
                size="compact-sm"
                ml="auto"
                onClick={() => onChange(_.mapObject(override, () => undefined))}
              >
                {t`Reset to template`}
              </Button>
            )}
          </Group>
          {parameter.description && (
            <Text c="text-secondary">{parameter.description}</Text>
          )}
        </Stack>
        <Group gap="xl" align="flex-start">
          <Switch
            label={t`Required`}
            description={templateHints.required}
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
            description={templateHints.hidden}
            checked={override.hidden ?? parameter.hidden ?? false}
            disabled={readOnly || parameter.hidden === true}
            onChange={(event) =>
              onChange({
                hidden: event.currentTarget.checked ? true : undefined,
              })
            }
          />
        </Group>
        {parameter.type === "list" ? (
          <TemplateListParameterInputs
            parameter={parameter}
            override={override}
            templateHints={templateHints}
            getFieldError={getFieldError}
            getItemFieldError={getItemFieldError}
            readOnly={readOnly}
            onChange={onChange}
          />
        ) : (
          <Group gap="md" align="flex-start">
            <HttpParameterValueInput
              type={parameter.type}
              values={
                parameter.type === "enum"
                  ? (override.values ?? parameter.values)
                  : undefined
              }
              value={
                Array.isArray(override.default) ? undefined : override.default
              }
              label={t`Default`}
              description={templateHints.default}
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
              descriptions={{
                min: templateHints.min,
                max: templateHints.max,
                max_length: templateHints.max_length,
              }}
              getFieldError={getFieldError}
              disabled={readOnly}
              isInline
              onChange={onChange}
            />
            {parameter.type === "enum" && (
              <TemplateValuesSelect
                templateValues={parameter.values}
                values={override.values}
                description={templateHints.values}
                error={getFieldError("values")}
                disabled={readOnly}
                onChange={(values) => onChange({ values })}
              />
            )}
          </Group>
        )}
        <HttpActionErrorList
          messages={getErrorMessages(otherErrors, errorKey)}
        />
      </Stack>
    </Card>
  );
}

type TemplateListParameterInputsProps = {
  parameter: HttpActionListParameter;
  override: HttpActionProviderParameter;
  templateHints: TemplateHints;
  getFieldError: GetFieldError;
  getItemFieldError: GetItemFieldError;
  readOnly: boolean;
  onChange: (changes: OverrideChanges) => void;
};

function TemplateListParameterInputs({
  parameter,
  override,
  templateHints,
  getFieldError,
  getItemFieldError,
  readOnly,
  onChange,
}: TemplateListParameterInputsProps) {
  const { items } = parameter;
  const itemHints = getTemplateHints(
    getLimitSettings(items),
    override.items ?? {},
  );
  const isTemplateDefaultEmptyList = parameter.default?.length === 0;

  return (
    <Group gap="md" align="flex-start">
      <HttpParameterListDefaultInput
        itemType={items.type}
        values={
          items.type === "enum"
            ? (override.items?.values ?? items.values)
            : undefined
        }
        value={Array.isArray(override.default) ? override.default : undefined}
        label={t`Default`}
        description={templateHints.default}
        placeholder={getTemplateListDefaultPlaceholder(parameter.default)}
        error={getFieldError("default")}
        disabled={readOnly}
        isInline
        withEmptyListCheckbox={!isTemplateDefaultEmptyList}
        onChange={(value) => onChange({ default: value })}
      />
      <HttpParameterLimitInputs
        type={items.type}
        limits={override.items ?? {}}
        placeholders={getLimitPlaceholders(getParameterLimits(items))}
        descriptions={itemHints}
        getFieldError={getItemFieldError}
        disabled={readOnly}
        isInline
        onChange={(limits) => onChange({ items: limits })}
      />
      <HttpParameterLimitInputs
        type="list"
        limits={override}
        placeholders={getLimitPlaceholders(getParameterLimits(parameter))}
        descriptions={templateHints}
        getFieldError={getFieldError}
        disabled={readOnly}
        isInline
        onChange={onChange}
      />
      {items.type === "enum" && (
        <TemplateValuesSelect
          templateValues={items.values}
          values={override.items?.values}
          description={itemHints.values}
          error={getItemFieldError("values")}
          disabled={readOnly}
          onChange={(values) => onChange({ items: { values } })}
        />
      )}
    </Group>
  );
}

type TemplateValuesSelectProps = {
  templateValues: readonly string[];
  values: readonly string[] | undefined;
  description: string | undefined;
  error: string | undefined;
  disabled: boolean;
  /** Called with undefined when none is picked, which keeps all of the template's. */
  onChange: (values: string[] | undefined) => void;
};

/** The values of an enum, or of enum items, that the action keeps of the template's. */
function TemplateValuesSelect({
  templateValues,
  values = [],
  onChange,
  ...fieldProps
}: TemplateValuesSelectProps) {
  return (
    <MultiSelect
      {...fieldProps}
      w={SHORT_INPUT_WIDTH}
      inputWrapperOrder={INLINE_INPUT_WRAPPER_ORDER}
      label={t`Values`}
      placeholder={t`All of the template's`}
      data={templateValues}
      value={[...values]}
      onChange={(nextValues) =>
        onChange(nextValues.length > 0 ? nextValues : undefined)
      }
    />
  );
}

function getTypeLabel(parameter: HttpActionParameter): string {
  if (parameter.type !== "list") {
    return getParameterTypeLabel(parameter.type);
  }
  const itemTypeLabel = getParameterTypeLabel(parameter.items.type);
  return c("{0} is the type of each item of a list, such as Integer")
    .t`List of ${itemTypeLabel}`;
}
