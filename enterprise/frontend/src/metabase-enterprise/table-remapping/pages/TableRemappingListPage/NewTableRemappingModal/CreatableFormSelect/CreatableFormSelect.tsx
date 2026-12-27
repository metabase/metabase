import { useField } from "formik";

import { useCreatableSelect } from "metabase/common/hooks/use-creatable-select";
import { FormSelect, type FormSelectProps } from "metabase/forms";

type CreatableFormSelectProps = Omit<FormSelectProps, "data"> & {
  data: string[];
  isLoading: boolean;
};

export function CreatableFormSelect({
  data,
  name,
  isLoading,
  ...props
}: CreatableFormSelectProps) {
  const [{ value }] = useField<string | null>(name);
  const selectProps = useCreatableSelect({ data, value, isLoading });

  return <FormSelect {...props} {...selectProps} name={name} />;
}
