import type { ChangeEvent } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import {
  MultiSelect,
  Select,
  TagsInput,
  TextInput,
  type TextInputProps,
  Textarea,
} from "metabase/ui";
import type {
  HttpActionListItemType,
  HttpParameterListValue,
} from "metabase-types/api";

import {
  NUMBER_INPUT_WIDTH,
  SHORT_INPUT_WIDTH,
  isValueOfType,
} from "../../utils";
import { OptionalNumberInput } from "../HttpActionForm";

import {
  type HttpActionParameterFields,
  type HttpParameterValue,
  getBooleanOptions,
  getTextOrUndefined,
} from "./utils";

const MAX_SHORT_TEXT_LENGTH = 255;

type ParameterValueFieldProps = {
  /** What chooses the input: its type, an enum's values, and a list's items. */
  parameter: Pick<HttpActionParameterFields, "type" | "values" | "items">;
  value: HttpParameterValue | undefined;
  /** Called with undefined when the input is cleared, or a list's last item is removed. */
  onChange: (value: HttpParameterValue | undefined) => void;
  label: string;
  description?: string;
  error?: string;
  /** What an empty input means. */
  placeholder?: string;
  required?: boolean;
  /** The limits the input itself enforces on a number or a string. */
  min?: number;
  max?: number;
  maxLength?: number;
};

/**
 * An input of a test value of `parameter`'s type. A date is picked natively; a date and time is typed, since the native
 * picker shows nothing for a value with a zone offset. A string that can be over 255 characters long is typed in a text
 * area, and a list's items in a tags input.
 */
export function ParameterValueField({
  parameter,
  value,
  onChange,
  min,
  max,
  maxLength,
  ...fieldProps
}: ParameterValueFieldProps) {
  const hint = getFormatHint(parameter);
  const getInputProps = (width?: string): SharedInputProps => ({
    ...fieldProps,
    maw: width,
    description:
      [fieldProps.description, hint]
        .filter((part) => part !== undefined)
        .join(" ") || undefined,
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
  ) => onChange(getTextOrUndefined(event.target.value));
  return match(parameter.type)
    .with("integer", "number", (numericType) => (
      <OptionalNumberInput
        {...getInputProps(NUMBER_INPUT_WIDTH)}
        value={typeof value === "number" ? value : undefined}
        min={min}
        max={max}
        allowDecimal={numericType === "number"}
        onChange={(number) => onChange(number)}
      />
    ))
    .with("boolean", () => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        data={getBooleanOptions()}
        value={typeof value === "boolean" ? String(value) : null}
        clearable
        onChange={(option) =>
          onChange(option === null ? undefined : option === "true")
        }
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
    .with("string", () => {
      if ((maxLength ?? 0) > MAX_SHORT_TEXT_LENGTH) {
        return (
          <Textarea
            {...getInputProps()}
            autosize
            minRows={3}
            maxLength={maxLength}
            value={text}
            onChange={handleTextChange}
          />
        );
      }
      return (
        <TextInput
          {...getInputProps(SHORT_INPUT_WIDTH)}
          maxLength={maxLength}
          value={text}
          onChange={handleTextChange}
        />
      );
    })
    .with("date", () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        type="date"
        value={text}
        onChange={handleTextChange}
      />
    ))
    .with("datetime", () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        value={text}
        onChange={handleTextChange}
      />
    ))
    .exhaustive();
}

/** How to type a date and time, or a list's date: a single date is picked natively. */
function getFormatHint(
  parameter: ParameterValueFieldProps["parameter"],
): string | undefined {
  return match(
    parameter.type === "list" ? parameter.items?.type : parameter.type,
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
  "label" | "description" | "placeholder" | "required" | "error" | "maw"
>;

type ListValueInputProps = {
  items: HttpActionParameterFields["items"];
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
    placeholder: value?.length === 0 ? t`Empty list` : inputProps.placeholder,
    value: (value ?? []).map(String),
    onChange: (texts: string[]) =>
      onChange(
        texts.length > 0
          ? texts.map((text) => parseListItem(text, items?.type))
          : undefined,
      ),
  };
  return items?.type === "enum" ? (
    <MultiSelect {...listProps} data={items.values ?? []} />
  ) : (
    // an item can hold a comma, as a name or a decimal comma does, so only Enter and blur end one
    <TagsInput {...listProps} splitChars={[]} />
  );
}

/** `text` as an item of `itemType`: the number in it for a number item, else the text as typed. */
function parseListItem(
  text: string,
  itemType: HttpActionListItemType | undefined,
): string | number {
  const number = Number(text);
  return itemType !== undefined && isValueOfType(number, itemType)
    ? number
    : text;
}
