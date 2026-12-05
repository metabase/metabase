import type { ChangeEvent } from "react";
import { t } from "ttag";

import { Checkbox, TextInput, Textarea } from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";

import { SHORT_INPUT_WIDTH } from "../../utils";
import {
  HttpParameterListInput,
  HttpParameterValueInput,
  getTextOrUndefined,
} from "../HttpParameterInputs";

import type { HttpActionTestParameter, HttpActionTestValue } from "./types";
import { getTestValueError, isUnsettableBoolean } from "./utils";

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
  const error = getTestValueError(parameter, value);
  const text = typeof value === "string" ? value : "";
  const handleTextChange = (
    event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>,
  ) => onChange(getTextOrUndefined(event.target.value));

  if (parameter.type === "list") {
    const { items } = parameter;
    return (
      <HttpParameterListInput
        {...fieldProps}
        itemType={items.type}
        values={items.type === "enum" ? items.values : undefined}
        value={Array.isArray(value) ? value : undefined}
        error={error}
        disabled={false}
        onChange={onChange}
      />
    );
  }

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
        {...fieldProps}
        maw={SHORT_INPUT_WIDTH}
        type={parameter.type === "date" ? "date" : "datetime-local"}
        value={text}
        onChange={handleTextChange}
      />
    );
  }

  const isLongText =
    parameter.type === "string" &&
    parameter.max_length !== undefined &&
    parameter.max_length > MAX_SHORT_TEXT_LENGTH;
  if (isLongText) {
    return (
      <Textarea
        {...fieldProps}
        autosize
        minRows={3}
        maxLength={parameter.max_length}
        value={text}
        onChange={handleTextChange}
      />
    );
  }

  return (
    <HttpParameterValueInput
      {...fieldProps}
      type={parameter.type}
      values={parameter.values}
      value={Array.isArray(value) ? undefined : value}
      placeholder={parameter.type === "boolean" ? t`Not set` : undefined}
      error={error}
      disabled={false}
      min={parameter.min}
      max={parameter.max}
      maxLength={parameter.max_length}
      onChange={onChange}
    />
  );
}
