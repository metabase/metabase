import { useFormikContext } from "formik";
import type { ChangeEvent, JSX, ReactNode } from "react";
import { useCallback } from "react";

import { FormSwitch } from "metabase/forms";
import type { DatabaseData } from "metabase-types/api";

import { getSharedSwitchProps } from "../styles";

export interface DatabaseScheduleToggleFieldProps {
  name: string;
  title?: string;
  description?: ReactNode;
}

const DatabaseScheduleToggleField = ({
  name,
  title,
  description,
}: DatabaseScheduleToggleFieldProps): JSX.Element => {
  const { setFieldValue } = useFormikContext<DatabaseData>();

  const handleChange = useCallback(
    (event: ChangeEvent<HTMLInputElement>) => {
      void setFieldValue("is_full_sync", !event.target.checked);
      void setFieldValue("is_on_demand", false);
    },
    [setFieldValue],
  );

  return (
    <FormSwitch
      name={name}
      label={title}
      description={description}
      onChange={handleChange}
      mb="lg"
      {...getSharedSwitchProps()}
    />
  );
};

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default DatabaseScheduleToggleField;
