import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";

export function CustomVizSwitch() {
  const id = useId();
  const [{ value: isSynced }] = useField<boolean>("syncCustomViz");

  return (
    <Input.Wrapper
      id={id}
      label={t`Sync custom visualizations`}
      description={t`Syncs uploaded custom visualizations with their bundles. Custom visualizations served from a dev server don't sync.`}
    >
      <FormSwitch
        id={id}
        name="syncCustomViz"
        label={isSynced ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
