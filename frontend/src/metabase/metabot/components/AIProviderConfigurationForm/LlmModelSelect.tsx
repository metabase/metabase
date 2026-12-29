import type { ReactNode } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useLlmConnectionModels } from "metabase/metabot/hooks";
import { DefaultSelectItem, Select } from "metabase/ui";

type LlmModelSelectProps = {
  /** A model reference, `connection-key/model`. */
  value: string | null;
  onChange: (value: string | null) => void;
  label?: string;
  "aria-label"?: string;
  description?: string;
  placeholder?: string;
  clearable?: boolean;
  disabled?: boolean;
  error?: ReactNode;
  /** Show the reference itself when `value` is not one of the listed models. */
  showUnlistedValue?: boolean;
};

export function LlmModelSelect({
  value,
  onChange,
  label,
  "aria-label": ariaLabel,
  description,
  placeholder = t`Select a model`,
  clearable = false,
  disabled = false,
  error,
  showUnlistedValue = false,
}: LlmModelSelectProps) {
  const {
    modelOptions,
    modelNameByRef,
    isLoading,
    error: modelsError,
  } = useLlmConnectionModels();

  const isUnlisted = !isLoading && value != null && !(value in modelNameByRef);
  const data =
    showUnlistedValue && isUnlisted
      ? [
          { group: t`Unavailable`, items: [{ value, label: value }] },
          ...modelOptions,
        ]
      : modelOptions;

  return (
    <Select
      label={label}
      aria-label={ariaLabel}
      description={description}
      placeholder={isLoading ? t`Loading models...` : placeholder}
      error={
        modelsError
          ? getErrorMessage(modelsError, t`Unable to load models.`)
          : error
      }
      data={data}
      value={value}
      onChange={onChange}
      clearable={clearable}
      disabled={disabled || isLoading}
      searchable
      nothingFoundMessage={t`No models found`}
      renderOption={(item) => (
        <DefaultSelectItem
          {...item.option}
          selected={item.checked}
          label={modelNameByRef[item.option.value] ?? item.option.label}
        />
      )}
    />
  );
}
