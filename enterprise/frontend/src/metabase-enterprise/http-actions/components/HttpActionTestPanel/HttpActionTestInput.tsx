import { t } from "ttag";

import { Checkbox } from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";

import {
  type ParameterValue,
  ParameterValueField,
} from "../HttpParameterInputs";

import type { HttpActionTestParameter } from "./types";
import { getTestValueError, isUnsettableBoolean } from "./utils";

type HttpActionTestInputProps = {
  parameter: HttpActionTestParameter;
  value: ParameterValue | undefined;
  onChange: (value: ParameterValue | undefined) => void;
};

/** A parameter's input as a test sets it: a boolean that can't be left unset is a checkbox. */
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
  return (
    <ParameterValueField
      parameter={parameter}
      value={value}
      label={label}
      description={description}
      required={parameter.required ?? false}
      error={getTestValueError(parameter, value)}
      placeholder={parameter.type === "boolean" ? t`Not set` : undefined}
      min={parameter.min}
      max={parameter.max}
      maxLength={parameter.max_length}
      onChange={onChange}
    />
  );
}
