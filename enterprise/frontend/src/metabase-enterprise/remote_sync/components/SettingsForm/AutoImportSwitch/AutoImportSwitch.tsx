import { useField } from "formik";
import { msgid, ngettext, t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Input } from "metabase/ui";

const AUTO_IMPORT_ID = "remote-sync-auto-import";

export function AutoImportSwitch() {
  const [{ value: isAutoImport }] = useField<boolean>("autoImport");
  const rate = useSetting("remote-sync-auto-import-rate");

  return (
    <Input.Wrapper
      id={AUTO_IMPORT_ID}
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
        id={AUTO_IMPORT_ID}
        name="autoImport"
        label={isAutoImport ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
