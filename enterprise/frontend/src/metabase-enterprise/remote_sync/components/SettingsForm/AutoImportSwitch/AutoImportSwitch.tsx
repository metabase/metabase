import { useField } from "formik";
import { useId } from "react";
import { msgid, ngettext, t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Input } from "metabase/ui";

export function AutoImportSwitch() {
  const id = useId();
  const [{ value: isAutoImport }] = useField<boolean>("autoImport");
  const rate = useSetting("remote-sync-auto-import-rate");

  return (
    <Input.Wrapper
      id={id}
      label={t`Pull changes automatically`}
      description={
        rate != null
          ? ngettext(
              msgid`Checks the branch for changes every ${rate} minute.`,
              `Checks the branch for changes every ${rate} minutes.`,
              rate,
            )
          : t`Checks the branch for changes regularly.`
      }
    >
      <FormSwitch
        id={id}
        name="autoImport"
        label={isAutoImport ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
