import { useField } from "formik";
import { msgid, ngettext, t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Input } from "metabase/ui";

import { DEFAULT_AUTO_IMPORT_RATE_MINUTES } from "../../../constants";

const AUTO_IMPORT_ID = "remote-sync-auto-import";

export function AutoImportSwitch() {
  const [{ value: isAutoImport }] = useField<boolean>("autoImport");
  const rate =
    useSetting("remote-sync-auto-import-rate") ??
    DEFAULT_AUTO_IMPORT_RATE_MINUTES;

  return (
    <Input.Wrapper
      id={AUTO_IMPORT_ID}
      label={t`Pull changes automatically`}
      description={ngettext(
        msgid`Checks the branch for changes every ${rate} minute.`,
        `Checks the branch for changes every ${rate} minutes.`,
        rate,
      )}
    >
      <FormSwitch
        id={AUTO_IMPORT_ID}
        name="autoImport"
        label={isAutoImport ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
