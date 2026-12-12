import { t } from "ttag";

import type { HttpParameterType } from "../HttpParameterInputs";

type ScalarParameterType = Exclude<HttpParameterType, "list">;

const PARAMETER_TYPE_LABELS: Record<ScalarParameterType, () => string> = {
  string: () => t`String`,
  integer: () => t`Integer`,
  number: () => t`Number`,
  boolean: () => t`Boolean`,
  date: () => t`Date`,
  datetime: () => t`Date and time`,
  enum: () => t`Enum`,
};

export function getParameterTypeLabel(type: ScalarParameterType): string {
  return PARAMETER_TYPE_LABELS[type]();
}
