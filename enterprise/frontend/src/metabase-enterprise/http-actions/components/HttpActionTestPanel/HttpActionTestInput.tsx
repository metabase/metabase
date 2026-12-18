import type { ChangeEvent } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import {
  Checkbox,
  MultiSelect,
  NumberInput,
  Select,
  TagsInput,
  TextInput,
  type TextInputProps,
  Textarea,
} from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";
import type {
  HttpActionListItemType,
  HttpActionListItems,
  HttpActionParameter,
  HttpParameterListValue,
} from "metabase-types/api";

import {
  type HttpParameterValue,
  NUMBER_INPUT_WIDTH,
  SHORT_INPUT_WIDTH,
  isValueOfType,
} from "../../utils";

import { isNotNumberText, isUnsettableBoolean } from "./utils";

const MAX_SHORT_TEXT_LENGTH = 255;

type HttpActionTestInputProps = {
  parameter: HttpActionParameter;
  value: HttpParameterValue | undefined;
  /** Called with undefined when the input is cleared, or a list's last item is removed. */
  onChange: (value: HttpParameterValue | undefined) => void;
};

/**
 * A parameter's input as a test sets it, by its type. A boolean that can't be left unset is a checkbox. A date is
 * picked natively; a date and time is typed, since the native picker shows nothing for a value with a zone offset. A
 * string with a maximum length over 255 characters is typed in a text area, and a list's items in a tags input.
 */
export function HttpActionTestInput({
  parameter,
  value,
  onChange,
}: HttpActionTestInputProps) {
  const label = parameter.name ?? titleize(parameter.slug);
  const description = parameter.description ?? undefined;

  if (parameter.type === "boolean" && !isUnsettableBoolean(parameter)) {
    return (
      <Checkbox
        label={label}
        description={description}
        checked={value === true}
        onChange={(event) => onChange(event.currentTarget.checked)}
      />
    );
  }

  const hint = getFormatHint(parameter);
  const getInputProps = (width?: string): SharedInputProps => ({
    label,
    description:
      [description, hint].filter((part) => part !== undefined).join(" ") ||
      undefined,
    required: parameter.required ?? false,
    error: isNotNumberText(parameter, value) ? t`Enter a number.` : undefined,
    maw: width,
  });

  if (parameter.type === "list") {
    return (
      <ListValueInput
        items={parameter.items}
        value={Array.isArray(value) ? value : undefined}
        inputProps={getInputProps(SHORT_INPUT_WIDTH)}
        onChange={onChange}
      />
    );
  }

  const text = value === undefined || Array.isArray(value) ? "" : String(value);
  const handleTextChange = (
    event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>,
  ) => onChange(event.target.value === "" ? undefined : event.target.value);

  return match(parameter)
    .with({ type: P.union("integer", "number") }, ({ type, min, max }) => (
      <NumberInput
        {...getInputProps(NUMBER_INPUT_WIDTH)}
        value={
          typeof value === "number" || typeof value === "string" ? value : ""
        }
        min={min}
        max={max}
        allowDecimal={type === "number"}
        onChange={(number) => onChange(number === "" ? undefined : number)}
      />
    ))
    .with({ type: "boolean" }, () => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        placeholder={t`Not set`}
        data={[
          { value: "true", label: t`True` },
          { value: "false", label: t`False` },
        ]}
        value={typeof value === "boolean" ? String(value) : null}
        clearable
        onChange={(option) =>
          onChange(option === null ? undefined : option === "true")
        }
      />
    ))
    .with({ type: "enum" }, ({ values }) => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        data={values}
        value={typeof value === "string" ? value : null}
        clearable
        onChange={(option) => onChange(option ?? undefined)}
      />
    ))
    .with({ type: "string" }, ({ max_length }) =>
      (max_length ?? 0) > MAX_SHORT_TEXT_LENGTH ? (
        <Textarea
          {...getInputProps()}
          autosize
          minRows={3}
          maxLength={max_length}
          value={text}
          onChange={handleTextChange}
        />
      ) : (
        <TextInput
          {...getInputProps(SHORT_INPUT_WIDTH)}
          maxLength={max_length}
          value={text}
          onChange={handleTextChange}
        />
      ),
    )
    .with({ type: "date" }, () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        type="date"
        value={text}
        onChange={handleTextChange}
      />
    ))
    .with({ type: "datetime" }, () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        value={text}
        onChange={handleTextChange}
      />
    ))
    .exhaustive();
}

/** How to type a date and time, or a list's date: a single date is picked natively. */
function getFormatHint(parameter: HttpActionParameter): string | undefined {
  return match(
    parameter.type === "list" ? parameter.items.type : parameter.type,
  )
    .with("date", () =>
      parameter.type === "list"
        ? t`As an ISO 8601 date: 2026-01-31.`
        : undefined,
    )
    .with(
      "datetime",
      () => t`As an ISO 8601 date and time: 2026-01-31T09:00:00.`,
    )
    .otherwise(() => undefined);
}

type SharedInputProps = Pick<
  TextInputProps,
  "label" | "description" | "required" | "error" | "maw"
>;

type ListValueInputProps = {
  items: HttpActionListItems;
  value: Readonly<HttpParameterListValue> | undefined;
  inputProps: SharedInputProps;
  onChange: (value: HttpParameterListValue | undefined) => void;
};

/** The items of a list value; an empty list says so in its placeholder. */
function ListValueInput({
  items,
  value,
  inputProps,
  onChange,
}: ListValueInputProps) {
  const listProps = {
    ...inputProps,
    placeholder: value?.length === 0 ? t`Empty list` : undefined,
    value: (value ?? []).map(String),
    onChange: (texts: string[]) =>
      onChange(
        texts.length > 0
          ? texts.map((text) => parseListItem(text, items.type))
          : undefined,
      ),
  };
  return items.type === "enum" ? (
    <MultiSelect {...listProps} data={items.values} />
  ) : (
    // an item can hold a comma, as a name or a decimal comma does, so only Enter and blur end one
    <TagsInput {...listProps} splitChars={[]} />
  );
}

/** `text` as an item of `itemType`: the number in it for a number item, else the text as typed. */
function parseListItem(
  text: string,
  itemType: HttpActionListItemType,
): string | number {
  const number = Number(text);
  return isValueOfType(number, itemType) ? number : text;
}
