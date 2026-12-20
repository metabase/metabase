/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { useListDatabaseIdFieldsQuery } from "metabase/api";
import { LabelWithInfo } from "metabase/common/components/LabelWithInfo";
import { FkTargetPicker } from "metabase/metadata/components";
import { Stack } from "metabase/ui";
import type { DatabaseId, DatasetColumn, FieldId } from "metabase-types/api";

interface Props {
  databaseId: DatabaseId;
  field: DatasetColumn;
  onChange: (value: FieldId | null) => void;
}

export const DatasetFieldMetadataFkTargetPicker = ({
  databaseId,
  field,
  onChange,
}: Props) => {
  const id = useId();
  const [formField, _meta, { setValue }] = useField("fk_target_field_id");
  const { data: idFields = [] } = useListDatabaseIdFieldsQuery({
    id: databaseId,
  });

  const handleChange = (value: FieldId | null) => {
    setValue(value);
    onChange(value);
  };

  return (
    <Stack gap="xs">
      <LabelWithInfo
        label={t`Foreign key target`}
        info={t`Clicking a value of this column opens its record in the target table. Joins to related tables use the foreign key of the database column this column maps to, not this setting.`}
        htmlFor={id}
      />
      <FkTargetPicker
        id={id}
        comboboxProps={{
          width: 300,
        }}
        field={field}
        fw="bold"
        idFields={idFields}
        value={formField.value}
        onChange={handleChange}
      />
    </Stack>
  );
};
