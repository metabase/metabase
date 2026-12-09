import type { ChangeEvent } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import {
  Checkbox,
  Select,
  TextInput,
  type TextInputProps,
  Textarea,
} from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";

import {
  type HttpActionParameterFields,
  type HttpParameterValue,
  NUMBER_INPUT_WIDTH,
  SHORT_INPUT_WIDTH,
} from "../../utils";

import { OptionalNumberInput } from "./OptionalNumberInput";
import { isUnsettableBoolean } from "./utils";

const MAX_SHORT_TEXT_LENGTH = 255;

type HttpActionTestInputProps = {
  parameter: HttpActionParameterFields;
  value: HttpParameterValue | undefined;
  /** Called with undefined when the input is cleared. */
  onChange: (value: HttpParameterValue | undefined) => void;
};

/**
 * A parameter's input as a test sets it, by its type. A boolean that can't be left unset is a checkbox. A date is
 * picked natively; a date and time is typed, since the native picker shows nothing for a value with a zone offset. A
 * string with a maximum length over 255 characters is typed in a text area.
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

  const hint =
    parameter.type === "datetime"
      ? t`As an ISO 8601 date and time: 2026-01-31T09:00:00.`
      : undefined;
  const getInputProps = (width?: string): SharedInputProps => ({
    label,
    description:
      [description, hint].filter((part) => part !== undefined).join(" ") ||
      undefined,
    required: parameter.required ?? false,
    error: Number.isNaN(value) ? t`Enter a number.` : undefined,
    maw: width,
  });
  const text = value === undefined ? "" : String(value);
  const handleTextChange = (
    event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>,
  ) => onChange(event.target.value === "" ? undefined : event.target.value);

  return match(parameter.type)
    .with("integer", "number", (numericType) => (
      <OptionalNumberInput
        {...getInputProps(NUMBER_INPUT_WIDTH)}
        value={typeof value === "number" ? value : undefined}
        min={parameter.min}
        max={parameter.max}
        allowDecimal={numericType === "number"}
        onChange={onChange}
      />
    ))
    .with("boolean", () => (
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
      (parameter.max_length ?? 0) > MAX_SHORT_TEXT_LENGTH ? (
        <Textarea
          {...getInputProps()}
          autosize
          minRows={3}
          maxLength={parameter.max_length}
          value={text}
          onChange={handleTextChange}
        />
      ) : (
        <TextInput
          {...getInputProps(SHORT_INPUT_WIDTH)}
          maxLength={parameter.max_length}
          value={text}
          onChange={handleTextChange}
        />
      ),
    )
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

type SharedInputProps = Pick<
  TextInputProps,
  "label" | "description" | "required" | "error" | "maw"
>;
