import type { ChangeEvent } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { Checkbox, Select, TextInput, Textarea } from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";

import { NUMBER_INPUT_WIDTH, SHORT_INPUT_WIDTH } from "../../utils";
import { OptionalNumberInput } from "../OptionalNumberInput";

import type { HttpActionTestParameter, HttpActionTestValue } from "./types";
import { isUnsettableBoolean } from "./utils";

const MAX_SHORT_TEXT_LENGTH = 255;

type HttpActionTestInputProps = {
  parameter: HttpActionTestParameter;
  value: HttpActionTestValue | undefined;
  onChange: (value: HttpActionTestValue | undefined) => void;
};

export function HttpActionTestInput({
  parameter,
  value,
  onChange,
}: HttpActionTestInputProps) {
  const fieldProps = {
    label: parameter.name ?? titleize(parameter.slug),
    description: parameter.description ?? undefined,
    required: parameter.required ?? false,
  };
  const text = typeof value === "string" ? value : "";
  const handleTextChange = (
    event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>,
  ) => onChange(event.target.value === "" ? undefined : event.target.value);

  return match(parameter.type)
    .with("integer", "number", (type) => (
      <OptionalNumberInput
        {...fieldProps}
        maw={NUMBER_INPUT_WIDTH}
        error={Number.isNaN(value) ? t`Enter a number.` : undefined}
        min={parameter.min}
        max={parameter.max}
        allowDecimal={type === "number"}
        value={typeof value === "number" ? value : undefined}
        onChange={onChange}
      />
    ))
    .with("enum", () => (
      <Select
        {...fieldProps}
        maw={SHORT_INPUT_WIDTH}
        data={parameter.values ?? []}
        value={typeof value === "string" ? value : null}
        clearable
        onChange={(selected: string | null) => onChange(selected ?? undefined)}
      />
    ))
    .with("boolean", () =>
      isUnsettableBoolean(parameter) ? (
        <Select
          {...fieldProps}
          maw={SHORT_INPUT_WIDTH}
          data={[
            { value: "true", label: t`True` },
            { value: "false", label: t`False` },
          ]}
          value={typeof value === "boolean" ? String(value) : null}
          placeholder={t`Not set`}
          clearable
          onChange={(selected: string | null) =>
            onChange(selected === null ? undefined : selected === "true")
          }
        />
      ) : (
        <Checkbox
          label={fieldProps.label}
          description={fieldProps.description}
          checked={value === true}
          onChange={(event) => onChange(event.currentTarget.checked)}
        />
      ),
    )
    .with("date", "datetime", (type) => (
      <TextInput
        {...fieldProps}
        maw={SHORT_INPUT_WIDTH}
        type={type === "date" ? "date" : "datetime-local"}
        value={text}
        onChange={handleTextChange}
      />
    ))
    .with("string", () =>
      parameter.max_length !== undefined &&
      parameter.max_length > MAX_SHORT_TEXT_LENGTH ? (
        <Textarea
          {...fieldProps}
          autosize
          minRows={3}
          maxLength={parameter.max_length}
          value={text}
          onChange={handleTextChange}
        />
      ) : (
        <TextInput
          {...fieldProps}
          maw={SHORT_INPUT_WIDTH}
          maxLength={parameter.max_length}
          value={text}
          onChange={handleTextChange}
        />
      ),
    )
    .exhaustive();
}
