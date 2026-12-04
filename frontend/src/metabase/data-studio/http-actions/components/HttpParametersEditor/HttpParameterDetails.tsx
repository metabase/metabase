import { match } from "ts-pattern";
import { t } from "ttag";

import {
  Alert,
  Button,
  Code,
  Group,
  Icon,
  Select,
  Stack,
  Switch,
  TagsInput,
  Text,
  TextInput,
  Textarea,
  Title,
} from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";
import type { HttpActionParameter } from "metabase-types/api";

import {
  type HttpActionErrors,
  type HttpActionParameterItem,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { NUMBER_INPUT_WIDTH, SHORT_INPUT_WIDTH } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { OptionalNumberInput } from "../OptionalNumberInput";

import {
  type HttpActionParameterFields,
  getParameterTypeOptions,
  updateHttpActionParameter,
} from "./utils";

/** The fields that show their own errors; the pane lists the parameter's other errors above them. */
const FIELDS_WITH_ERRORS = [
  "name",
  "description",
  "type",
  "values",
  "default",
  "min",
  "max",
  "max_length",
] as const;

type FieldWithError = (typeof FIELDS_WITH_ERRORS)[number];
type GetFieldError = (field: FieldWithError) => string | undefined;

type HttpParameterDetailsProps = {
  item: HttpActionParameterItem;
  errors: HttpActionErrors;
  /** The key of the parameter among `errors`: `http_action.parameters[i]`. */
  errorKey: string;
  readOnly: boolean;
  onChange: (parameter: HttpActionParameter) => void;
  onRemove: () => void;
};

export function HttpParameterDetails({
  item: { parameter, isUsed },
  errors,
  errorKey,
  readOnly,
  onChange,
  onRemove,
}: HttpParameterDetailsProps) {
  const update = (changes: Partial<HttpActionParameterFields>) =>
    onChange(updateHttpActionParameter(parameter, changes));
  const getFieldError: GetFieldError = (field) =>
    errors[`${errorKey}.${field}`];
  const fieldErrorKeys = FIELDS_WITH_ERRORS.map(
    (field) => `${errorKey}.${field}`,
  );
  const otherErrors: HttpActionErrors = Object.fromEntries(
    Object.entries(errors).filter(([key]) => !fieldErrorKeys.includes(key)),
  );

  return (
    <Stack gap="lg" data-testid="http-parameter-details">
      <Group justify="space-between">
        <Title order={4}>{t`Parameter details`}</Title>
        {!readOnly && !isUsed && (
          <Button
            variant="subtle"
            color="negative"
            leftSection={<Icon name="trash" />}
            onClick={onRemove}
          >
            {t`Remove`}
          </Button>
        )}
      </Group>
      {!isUsed && (
        <Alert color="warning" icon={<Icon name="warning" />}>
          {t`No placeholder in the request uses this parameter.`}
        </Alert>
      )}
      <HttpActionErrorList messages={getErrorMessages(otherErrors, errorKey)} />
      <Stack gap="xs">
        <Text fw="bold">{t`Placeholder`}</Text>
        <Code w="fit-content">{`{{params.${parameter.slug}}}`}</Code>
      </Stack>
      <TextInput
        maw={SHORT_INPUT_WIDTH}
        label={t`Label`}
        description={t`What a form shows for it.`}
        error={getFieldError("name")}
        value={parameter.name ?? ""}
        placeholder={titleize(parameter.slug)}
        disabled={readOnly}
        onChange={(event) =>
          update({ name: getTextOrUndefined(event.target.value) })
        }
      />
      <Textarea
        label={t`Description`}
        error={getFieldError("description")}
        value={parameter.description ?? ""}
        disabled={readOnly}
        onChange={(event) =>
          update({ description: getTextOrUndefined(event.target.value) })
        }
      />
      <Select
        maw={SHORT_INPUT_WIDTH}
        label={t`Type`}
        error={getFieldError("type")}
        data={getParameterTypeOptions()}
        value={parameter.type}
        allowDeselect={false}
        disabled={readOnly}
        onChange={(type) => update({ type })}
      />
      {parameter.type === "enum" && (
        <TagsInput
          maw={SHORT_INPUT_WIDTH}
          label={t`Values`}
          description={t`The values it can have.`}
          error={getFieldError("values")}
          value={parameter.values}
          disabled={readOnly}
          onChange={(values) => update({ values })}
        />
      )}
      <Switch
        label={t`Required`}
        checked={parameter.required ?? false}
        disabled={readOnly}
        onChange={(event) => update({ required: event.currentTarget.checked })}
      />
      <Switch
        label={t`Hidden`}
        description={t`The caller can't set it, so it always has its default.`}
        checked={parameter.hidden ?? false}
        disabled={readOnly}
        onChange={(event) => update({ hidden: event.currentTarget.checked })}
      />
      <HttpParameterDefaultInput
        parameter={parameter}
        error={getFieldError("default")}
        readOnly={readOnly}
        onChange={(value) => update({ default: value })}
      />
      <HttpParameterLimitInputs
        parameter={parameter}
        getFieldError={getFieldError}
        readOnly={readOnly}
        onChange={update}
      />
    </Stack>
  );
}

type HttpParameterDefaultInputProps = {
  parameter: HttpActionParameter;
  error: string | undefined;
  readOnly: boolean;
  onChange: (value: string | number | boolean | undefined) => void;
};

function HttpParameterDefaultInput({
  parameter,
  error,
  readOnly,
  onChange,
}: HttpParameterDefaultInputProps) {
  const label = t`Default`;
  const placeholder = t`No default`;

  return match(parameter)
    .with({ type: "integer" }, { type: "number" }, (numeric) => (
      <OptionalNumberInput
        maw={NUMBER_INPUT_WIDTH}
        label={label}
        error={error}
        placeholder={placeholder}
        value={numeric.default}
        allowDecimal={numeric.type === "number"}
        disabled={readOnly}
        onChange={onChange}
      />
    ))
    .with({ type: "boolean" }, (boolean) => (
      <Select
        maw={SHORT_INPUT_WIDTH}
        label={label}
        error={error}
        placeholder={placeholder}
        data={[
          { value: "true", label: t`True` },
          { value: "false", label: t`False` },
        ]}
        value={boolean.default === undefined ? null : String(boolean.default)}
        clearable
        disabled={readOnly}
        onChange={(value: string | null) =>
          onChange(value === null ? undefined : value === "true")
        }
      />
    ))
    .with({ type: "enum" }, (enumParameter) => (
      <Select
        maw={SHORT_INPUT_WIDTH}
        label={label}
        error={error}
        placeholder={placeholder}
        data={enumParameter.values}
        value={enumParameter.default ?? null}
        clearable
        disabled={readOnly}
        onChange={(value: string | null) => onChange(value ?? undefined)}
      />
    ))
    .with(
      { type: "string" },
      { type: "date" },
      { type: "datetime" },
      (text) => (
        <TextInput
          maw={SHORT_INPUT_WIDTH}
          label={label}
          error={error}
          description={match(text.type)
            .with("date", () => t`As an ISO 8601 date: 2026-01-31.`)
            .with(
              "datetime",
              () => t`As an ISO 8601 date and time: 2026-01-31T09:00:00.`,
            )
            .with("string", () => undefined)
            .exhaustive()}
          placeholder={placeholder}
          value={text.default ?? ""}
          disabled={readOnly}
          onChange={(event) => onChange(getTextOrUndefined(event.target.value))}
        />
      ),
    )
    .exhaustive();
}

type HttpParameterLimitInputsProps = {
  parameter: HttpActionParameter;
  getFieldError: GetFieldError;
  readOnly: boolean;
  onChange: (changes: Partial<HttpActionParameterFields>) => void;
};

function HttpParameterLimitInputs({
  parameter,
  getFieldError,
  readOnly,
  onChange,
}: HttpParameterLimitInputsProps) {
  return match(parameter)
    .with({ type: "integer" }, { type: "number" }, (numeric) => (
      <Group align="flex-start">
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          label={t`Minimum`}
          error={getFieldError("min")}
          placeholder={t`No minimum`}
          value={numeric.min}
          allowDecimal={numeric.type === "number"}
          disabled={readOnly}
          onChange={(min) => onChange({ min })}
        />
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          label={t`Maximum`}
          error={getFieldError("max")}
          placeholder={t`No maximum`}
          value={numeric.max}
          allowDecimal={numeric.type === "number"}
          disabled={readOnly}
          onChange={(max) => onChange({ max })}
        />
      </Group>
    ))
    .with({ type: "string" }, (text) => (
      <OptionalNumberInput
        maw={NUMBER_INPUT_WIDTH}
        label={t`Maximum length`}
        error={getFieldError("max_length")}
        description={t`Without one, at most 65,536 characters.`}
        placeholder={t`No maximum`}
        value={text.max_length}
        min={1}
        allowDecimal={false}
        disabled={readOnly}
        onChange={(max_length) => onChange({ max_length })}
      />
    ))
    .otherwise(() => null);
}

function getTextOrUndefined(text: string) {
  return text === "" ? undefined : text;
}
