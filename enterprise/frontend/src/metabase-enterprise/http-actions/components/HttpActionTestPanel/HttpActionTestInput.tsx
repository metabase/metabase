import type { ChangeEvent } from "react";
import { t } from "ttag";

import { Checkbox, TextInput, Textarea } from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";

import { SHORT_INPUT_WIDTH } from "../../utils";
import {
  type ParameterValue,
  ParameterValueField,
  getTextOrUndefined,
} from "../HttpParameterInputs";

import type { HttpActionTestParameter } from "./types";
import { getTestValueError, isUnsettableBoolean } from "./utils";

const MAX_SHORT_TEXT_LENGTH = 255;

type HttpActionTestInputProps = {
  parameter: HttpActionTestParameter;
  value: ParameterValue | undefined;
  onChange: (value: ParameterValue | undefined) => void;
};

/** A parameter's input as a test sets it, which can differ from how its default is typed. */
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
  const textProps = {
    ...fieldProps,
    value: typeof value === "string" ? value : "",
    onChange: (event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
      onChange(getTextOrUndefined(event.target.value)),
  };

  if (parameter.type === "boolean" && !isUnsettableBoolean(parameter)) {
    return (
      <Checkbox
        label={fieldProps.label}
        description={fieldProps.description}
        checked={value === true}
        onChange={(event) => onChange(event.currentTarget.checked)}
      />
    );
  }
  // a test picks dates natively, where a default is typed as ISO 8601 text
  if (parameter.type === "date" || parameter.type === "datetime") {
    return (
      <TextInput
        {...textProps}
        maw={SHORT_INPUT_WIDTH}
        type={parameter.type === "date" ? "date" : "datetime-local"}
      />
    );
  }
  if (
    parameter.type === "string" &&
    (parameter.max_length ?? 0) > MAX_SHORT_TEXT_LENGTH
  ) {
    return (
      <Textarea
        {...textProps}
        autosize
        minRows={3}
        maxLength={parameter.max_length}
      />
    );
  }
  return (
    <ParameterValueField
      {...fieldProps}
      parameter={parameter}
      value={value}
      error={getTestValueError(parameter, value)}
      placeholder={parameter.type === "boolean" ? t`Not set` : undefined}
      min={parameter.min}
      max={parameter.max}
      maxLength={parameter.max_length}
      onChange={onChange}
    />
  );
}
