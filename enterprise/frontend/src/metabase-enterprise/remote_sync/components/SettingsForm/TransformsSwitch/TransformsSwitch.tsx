import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";

export function TransformsSwitch() {
  const id = useId();
  const [{ value: isSynced }] = useField<boolean>("syncTransforms");

  return (
    <Input.Wrapper
      id={id}
      label={t`Sync transforms`}
      description={t`Syncs transforms with their folders, tags, and tests, and Python libraries. Transform jobs don't sync: each instance has its own.`}
    >
      <FormSwitch
        id={id}
        name="syncTransforms"
        label={isSynced ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
