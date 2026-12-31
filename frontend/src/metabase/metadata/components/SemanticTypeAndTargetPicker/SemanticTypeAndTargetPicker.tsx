import type { ReactNode } from "react";

import { getFieldCurrency } from "metabase/metadata/utils/field";
import { Flex, Icon, type SelectProps, Stack, rem } from "metabase/ui";
import { isCurrency, isFK } from "metabase-lib/v1/types/utils/isa";
import type { Field, FieldId } from "metabase-types/api";

import { CurrencyPicker } from "../CurrencyPicker";
import { FkTargetPicker } from "../FkTargetPicker";
import { SemanticTypePicker } from "../SemanticTypePicker";

interface SemanticTypeAndTargetPickerProps {
  description?: string;
  field: Field;
  idFields: Field[];
  label?: string;
  selectProps?: Omit<SelectProps, "data" | "value" | "onChange">;
  semanticTypeError?: ReactNode;
  isLoadingIdFields?: boolean;
  onChange: (
    patch: Partial<
      Pick<Field, "semantic_type" | "fk_target_field_id" | "settings">
    >,
  ) => void;
}

export const SemanticTypeAndTargetPicker = ({
  description,
  field,
  idFields,
  label,
  selectProps,
  semanticTypeError,
  isLoadingIdFields,
  onChange,
}: SemanticTypeAndTargetPickerProps) => {
  const showFKTargetSelect = isFK(field);
  const showCurrencyTypeSelect = isCurrency(field);

  const handleChangeSemanticType = (semanticType: string | null) => {
    // If we are changing the field from a FK to something else, we should delete any FKs present
    if (field.fk_target_field_id != null && isFK(field)) {
      onChange({
        semantic_type: semanticType,
        fk_target_field_id: null,
      });
    } else {
      onChange({
        semantic_type: semanticType,
      });
    }
  };

  const handleChangeCurrency = (currency: string) => {
    onChange({
      settings: { ...field.settings, currency },
    });
  };

  const handleChangeTarget = (fieldId: FieldId | null) => {
    onChange({
      fk_target_field_id: fieldId,
    });
  };

  return (
    <Stack gap={0}>
      <SemanticTypePicker
        {...selectProps}
        description={description}
        error={semanticTypeError}
        field={field}
        label={label}
        value={field.semantic_type}
        onChange={handleChangeSemanticType}
      />

      {showCurrencyTypeSelect && (
        <>
          <Flex ml={rem(12)}>
            <Icon
              name="sub_input"
              width={2}
              height={16}
              color="border-neutral"
              aria-hidden
            />
          </Flex>

          <CurrencyPicker
            {...selectProps}
            value={getFieldCurrency(field.settings)}
            onChange={handleChangeCurrency}
          />
        </>
      )}

      {showFKTargetSelect && (
        <>
          <Flex ml={rem(12)}>
            <Icon
              name="sub_input"
              width={2}
              height={16}
              color="border-neutral"
              aria-hidden
            />
          </Flex>

          <FkTargetPicker
            {...selectProps}
            field={field}
            idFields={idFields}
            isLoading={isLoadingIdFields}
            value={field.fk_target_field_id}
            onChange={handleChangeTarget}
          />
        </>
      )}
    </Stack>
  );
};
