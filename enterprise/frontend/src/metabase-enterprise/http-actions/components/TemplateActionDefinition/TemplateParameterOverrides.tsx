import { useField } from "formik";
import { c, t } from "ttag";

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
  HttpActionListItems,
  HttpActionParameter,
  HttpActionProviderParameter,
} from "metabase-types/api";

import { SHORT_INPUT_WIDTH } from "../../utils";
import {
  ErrorList,
  FormSection,
  useFormReadOnly,
  useHttpActionField,
} from "../HttpActionForm";
import {
  FormParameterLimitInputs,
  FormParameterValueField,
  INLINE_INPUT_WRAPPER_ORDER,
} from "../HttpParameterInputs";
import { getParameterTypeLabel } from "../HttpParametersEditor";

import {
  PARAMETERS_KEY,
  compact,
  formatTemplateSetting,
  getLimitPlaceholders,
  getTemplateHints,
  narrowParameter,
} from "./utils";

/** The fields of an override that show their own errors; the card lists its other errors below them. */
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
];

export function TemplateParameterOverrides({
  parameters,
}: {
  parameters: HttpActionParameter[];
}) {
  return (
    <FormSection
      label={t`Parameters`}
      description={t`What the app sends when it runs the action. The action can only narrow the template's parameters: tighten a limit, keep some of the values, require one, or hide one with a default, which fixes its value.`}
    >
      {parameters.length > 0 ? (
        <Stack gap="md">
          {parameters.map((parameter) => (
            <ParameterOverride key={parameter.slug} parameter={parameter} />
          ))}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`The template has no parameters.`}</Text>
      )}
      <ErrorList
        prefix={PARAMETERS_KEY}
        except={parameters.map(({ slug }) => `${PARAMETERS_KEY}.${slug}`)}
      />
    </FormSection>
  );
}

function ParameterOverride({ parameter }: { parameter: HttpActionParameter }) {
  const name = `${PARAMETERS_KEY}.${parameter.slug}`;
  const [{ value: override }, , { setValue }] = useField<
    HttpActionProviderParameter | undefined
  >(name);
  const readOnly = useFormReadOnly();
  const label = parameter.name ?? titleize(parameter.slug);
  const hints = getTemplateHints(parameter, override);
  const items = parameter.type === "list" ? parameter.items : undefined;

  return (
    <Card withBorder component="section" aria-label={label}>
      <Stack gap="md">
        <Stack gap="xs">
          <Group gap="sm">
            <Text fw="bold">{label}</Text>
            <Code>{`{{params.${parameter.slug}}}`}</Code>
            <Text c="text-secondary">{getTypeLabel(parameter)}</Text>
            {!readOnly && compact(override) !== undefined && (
              <Button
                variant="subtle"
                size="compact-sm"
                ml="auto"
                onClick={() => setValue(undefined)}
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
          <OverrideSwitch
            name={`${name}.required`}
            label={t`Required`}
            description={hints.required}
            templateValue={parameter.required}
          />
          <OverrideSwitch
            name={`${name}.hidden`}
            label={t`Hidden`}
            description={hints.hidden}
            templateValue={parameter.hidden}
          />
        </Group>
        <Group gap="md" align="flex-start">
          <FormParameterValueField
            name={`${name}.default`}
            parameter={narrowParameter(parameter, override)}
            label={t`Default`}
            description={hints.default}
            placeholder={
              parameter.default === undefined
                ? t`No default`
                : formatTemplateSetting("default", parameter.default)
            }
            isInline
            // a template's empty list default already means what the checkbox would set
            withEmptyListCheckbox={
              parameter.type === "list" && parameter.default?.length !== 0
            }
          />
          {items !== undefined && (
            <NarrowingInputs
              name={`${name}.items`}
              template={items}
              hints={getTemplateHints(items, override?.items)}
            />
          )}
          <NarrowingInputs name={name} template={parameter} hints={hints} />
        </Group>
        <ErrorList
          prefix={name}
          fieldKeys={FIELDS_WITH_ERRORS.map((field) => `${name}.${field}`)}
        />
      </Stack>
    </Card>
  );
}

type OverrideSwitchProps = {
  name: string;
  label: string;
  description: string | undefined;
  templateValue: boolean | undefined;
};

/** A setting the action can turn on but not off: one the template turns on stays on. */
function OverrideSwitch({
  name,
  templateValue,
  ...props
}: OverrideSwitchProps) {
  const { value, setValue, readOnly } = useHttpActionField<boolean>(name);
  return (
    <Switch
      {...props}
      checked={value ?? templateValue ?? false}
      disabled={readOnly || templateValue === true}
      onChange={(event) =>
        setValue(event.currentTarget.checked ? true : undefined)
      }
    />
  );
}

type NarrowingInputsProps = {
  name: string;
  template: HttpActionParameter | HttpActionListItems;
  hints: ReturnType<typeof getTemplateHints>;
};

/**
 * The limits a parameter or its items can tighten, and the values of an enum it keeps of the template's, none picked
 * keeping all.
 */
function NarrowingInputs({ name, template, hints }: NarrowingInputsProps) {
  const values = useHttpActionField<string[]>(`${name}.values`);
  return (
    <>
      <FormParameterLimitInputs
        name={name}
        type={template.type}
        placeholders={getLimitPlaceholders(template)}
        descriptions={hints}
        isInline
      />
      {template.type === "enum" && (
        <MultiSelect
          w={SHORT_INPUT_WIDTH}
          inputWrapperOrder={INLINE_INPUT_WRAPPER_ORDER}
          label={t`Values`}
          description={hints.values}
          placeholder={t`All of the template's`}
          error={values.error}
          disabled={values.readOnly}
          data={template.values}
          value={values.value ?? []}
          onChange={values.setValue}
        />
      )}
    </>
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
