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

import type { ParameterItem } from "../../hooks/use-http-request-form";
import { SHORT_INPUT_WIDTH } from "../../utils";
import { ErrorList, useFormErrors, useFormReadOnly } from "../HttpActionForm";
import {
  ParameterLimitInputs,
  ParameterValueField,
  getParameterLimits,
  getTextOrUndefined,
} from "../HttpParameterInputs";

import {
  type HttpActionParameterFields,
  getListItemTypeOptions,
  getParameterTypeOptions,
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
  "items.values",
  "items.min",
  "items.max",
  "items.max_length",
  "min_items",
  "max_items",
] as const;

type FieldWithError = (typeof FIELDS_WITH_ERRORS)[number];

type HttpParameterDetailsProps = {
  item: ParameterItem;
  /** The key of the parameter among the form's errors: `http_action.parameters[i]`. */
  errorKey: string;
  onChange: (changes: Partial<HttpActionParameterFields>) => void;
  onRemove: () => void;
};

export function HttpParameterDetails({
  item: { parameter, isUsed },
  errorKey,
  onChange: update,
  onRemove,
}: HttpParameterDetailsProps) {
  const errors = useFormErrors();
  const readOnly = useFormReadOnly();
  const getFieldError = (field: FieldWithError) =>
    errors[`${errorKey}.${field}`];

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
      <ErrorList
        prefix={errorKey}
        fieldKeys={FIELDS_WITH_ERRORS.map((field) => `${errorKey}.${field}`)}
      />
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
      {parameter.type === "list" && (
        <Select
          maw={SHORT_INPUT_WIDTH}
          label={t`Item type`}
          data={getListItemTypeOptions()}
          value={parameter.items.type}
          allowDeselect={false}
          disabled={readOnly}
          onChange={(type) => update({ items: { type } })}
        />
      )}
      {parameter.type === "list" && parameter.items.type === "enum" && (
        <TagsInput
          maw={SHORT_INPUT_WIDTH}
          label={t`Values`}
          description={t`The values each item can have.`}
          error={getFieldError("items.values")}
          value={parameter.items.values}
          disabled={readOnly}
          onChange={(values) => update({ items: { values } })}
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
      <ParameterValueField
        parameter={parameter}
        value={parameter.default}
        label={t`Default`}
        placeholder={t`No default`}
        error={getFieldError("default")}
        readOnly={readOnly}
        withEmptyListCheckbox={parameter.type === "list"}
        onChange={(value) => update({ default: value })}
      />
      {parameter.type === "list" && (
        <ParameterLimitInputs
          type={parameter.items.type}
          limits={getParameterLimits(parameter.items)}
          getError={(field) => errors[`${errorKey}.items.${field}`]}
          readOnly={readOnly}
          onChange={(items) => update({ items })}
        />
      )}
      <ParameterLimitInputs
        type={parameter.type}
        limits={getParameterLimits(parameter)}
        getError={(field) => errors[`${errorKey}.${field}`]}
        readOnly={readOnly}
        onChange={update}
      />
    </Stack>
  );
}
