import { match } from "ts-pattern";
import { t } from "ttag";

import {
  Checkbox,
  MultiSelect,
  Select,
  Stack,
  TagsInput,
  TextInput,
  type TextInputProps,
} from "metabase/ui";
import type {
  HttpActionListItemType,
  HttpActionListItems,
  HttpActionScalarParameter,
  HttpParameterListValue,
} from "metabase-types/api";

import {
  NUMBER_INPUT_WIDTH,
  SHORT_INPUT_WIDTH,
  isListItemOfType,
} from "../../utils";
import { OptionalNumberInput, useHttpActionField } from "../HttpActionForm";
import { PlaceholderInput } from "../HttpRequestEditor";

import {
  type HttpParameterValue,
  INLINE_INPUT_WRAPPER_ORDER,
  getBooleanOptions,
  getDateFormatHint,
  getTextOrUndefined,
  parseBooleanOption,
} from "./utils";

/** What chooses a value's input: its type, an enum's values, and a list's items. */
export type ValueParameter =
  | { type: HttpActionScalarParameter["type"]; values?: readonly string[] }
  | { type: "list"; items: HttpActionListItems };

/** A value as its input reports it: a number item of a list that isn't one stays as its text, so it can be shown. */
export type ParameterValue = HttpParameterValue | HttpParameterListValue;

export type ParameterValueFieldProps = {
  parameter: ValueParameter;
  value: ParameterValue | undefined;
  /** Called with undefined when the input is cleared, or a list's last item is removed. */
  onChange: (value: ParameterValue | undefined) => void;
  label: string;
  description?: string;
  error?: string;
  /** What an empty input means. */
  placeholder?: string;
  /** The placeholders a string value completes to, such as `env.name`; without them it's plain text. */
  placeholderOptions?: readonly string[];
  required?: boolean;
  readOnly?: boolean;
  /** Whether it sits in a row with other inputs, so it takes its width instead of only being capped by it. */
  isInline?: boolean;
  /**
   * For a list's default: a "Default to an empty list" checkbox while it has no items, since removing the last item
   * leaves no default; an empty list says so in its placeholder.
   */
  withEmptyListCheckbox?: boolean;
  /** The limits the input itself enforces on a number or a string. */
  min?: number;
  max?: number;
  maxLength?: number;
};

/** An input of a value of `parameter`'s type: a default, a template's config value, an override or a test value. */
export function ParameterValueField({
  parameter,
  value,
  onChange,
  description,
  placeholderOptions,
  readOnly = false,
  isInline = false,
  withEmptyListCheckbox = false,
  min,
  max,
  maxLength,
  ...fieldProps
}: ParameterValueFieldProps) {
  const hint = getDateFormatHint(
    parameter.type === "list" ? parameter.items.type : parameter.type,
  );
  const getInputProps = (width: string): SharedInputProps => ({
    ...fieldProps,
    ...(isInline
      ? { w: width, inputWrapperOrder: INLINE_INPUT_WRAPPER_ORDER }
      : { maw: width }),
    description:
      [description, hint].filter((part) => part !== undefined).join(" ") ||
      undefined,
    disabled: readOnly,
  });

  if (parameter.type === "list") {
    return (
      <ListValueInput
        items={parameter.items}
        value={Array.isArray(value) ? value : undefined}
        withEmptyListCheckbox={withEmptyListCheckbox}
        inputProps={getInputProps(SHORT_INPUT_WIDTH)}
        onChange={onChange}
      />
    );
  }

  const text = value === undefined || Array.isArray(value) ? "" : String(value);
  return match(parameter.type)
    .with("integer", "number", (numericType) => (
      <OptionalNumberInput
        {...getInputProps(NUMBER_INPUT_WIDTH)}
        value={typeof value === "number" ? value : undefined}
        min={min}
        max={max}
        allowDecimal={numericType === "number"}
        onChange={onChange}
      />
    ))
    .with("boolean", () => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        data={getBooleanOptions()}
        value={typeof value === "boolean" ? String(value) : null}
        clearable
        onChange={(option) => onChange(parseBooleanOption(option))}
      />
    ))
    .with("enum", () => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        data={[...(parameter.values ?? [])]}
        value={typeof value === "string" ? value : null}
        clearable
        onChange={(option) => onChange(option ?? undefined)}
      />
    ))
    .with("string", () =>
      placeholderOptions !== undefined ? (
        <PlaceholderInput
          {...getInputProps(SHORT_INPUT_WIDTH)}
          value={text}
          placeholderOptions={placeholderOptions}
          onChange={(nextText) => onChange(getTextOrUndefined(nextText))}
        />
      ) : (
        <TextInput
          {...getInputProps(SHORT_INPUT_WIDTH)}
          maxLength={maxLength}
          value={text}
          onChange={(event) => onChange(getTextOrUndefined(event.target.value))}
        />
      ),
    )
    .with("date", "datetime", () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        value={text}
        onChange={(event) => onChange(getTextOrUndefined(event.target.value))}
      />
    ))
    .exhaustive();
}

type FormParameterValueFieldProps = Omit<
  ParameterValueFieldProps,
  "value" | "onChange" | "error" | "readOnly"
> & {
  /** The value's Formik path. */
  name: string;
  /** Where its error is, when that isn't `name`. */
  errorKey?: string;
};

/** [[ParameterValueField]] bound to the Formik value at `name`; a cleared value removes the key. */
export function FormParameterValueField({
  name,
  errorKey,
  ...fieldProps
}: FormParameterValueFieldProps) {
  // every value the input reports means what it says: `false` and `[]` are values, and a cleared input is undefined
  const { value, setValue, error, readOnly } =
    useHttpActionField<ParameterValue>(name, { errorKey, keepBlank: true });
  return (
    <ParameterValueField
      {...fieldProps}
      value={value}
      error={error}
      readOnly={readOnly}
      onChange={setValue}
    />
  );
}

type SharedInputProps = Pick<
  TextInputProps,
  | "label"
  | "description"
  | "placeholder"
  | "required"
  | "error"
  | "disabled"
  | "w"
  | "maw"
  | "inputWrapperOrder"
>;

type ListValueInputProps = {
  items: HttpActionListItems;
  value: Readonly<HttpParameterListValue> | undefined;
  withEmptyListCheckbox: boolean;
  inputProps: SharedInputProps;
  onChange: (value: HttpParameterListValue | undefined) => void;
};

function ListValueInput({
  items,
  value,
  withEmptyListCheckbox,
  inputProps,
  onChange,
}: ListValueInputProps) {
  const isEmptyList = value?.length === 0;
  const listProps = {
    ...inputProps,
    placeholder:
      withEmptyListCheckbox && isEmptyList
        ? t`Empty list`
        : inputProps.placeholder,
    value: (value ?? []).map(String),
    onChange: (texts: string[]) =>
      onChange(
        texts.length > 0
          ? texts.map((text) => parseListItem(text, items.type))
          : undefined,
      ),
  };
  const input =
    items.type === "enum" ? (
      <MultiSelect {...listProps} data={items.values} />
    ) : (
      // an item can hold a comma, as a name or a decimal comma does, so only Enter and blur end one
      <TagsInput {...listProps} splitChars={[]} />
    );
  if (!withEmptyListCheckbox) {
    return input;
  }

  return (
    <Stack gap="xs">
      {input}
      {(value === undefined || isEmptyList) && (
        <Checkbox
          label={t`Default to an empty list`}
          checked={isEmptyList}
          disabled={inputProps.disabled}
          onChange={(event) =>
            onChange(event.currentTarget.checked ? [] : undefined)
          }
        />
      )}
    </Stack>
  );
}

/** `text` as an item of `itemType`: the number in it for a number item, else the text as typed. */
function parseListItem(
  text: string,
  itemType: HttpActionListItemType,
): string | number {
  const number = Number(text);
  return isListItemOfType(number, itemType) ? number : text;
}
