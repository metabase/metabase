import { useField } from "formik";
import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { useSetting } from "metabase/settings";
import { Input } from "metabase/ui";
import type { GitSyncMode } from "metabase-types/api";

const AUTO_IMPORT_ID = "git-sync-auto-import";

type AutoImportSwitchProps = {
  mode: GitSyncMode;
};

export function AutoImportSwitch({ mode }: AutoImportSwitchProps) {
  const [{ value: isAutoImport }] = useField<boolean>("autoImport");
  const rate = useSetting("git-sync-auto-import-rate");

  return (
    <Input.Wrapper
      id={AUTO_IMPORT_ID}
      label={t`Pull changes automatically`}
      description={getDescription(mode, rate)}
    >
      <FormSwitch
        id={AUTO_IMPORT_ID}
        name="autoImport"
        label={isAutoImport ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}

function getDescription(
  mode: GitSyncMode,
  rate: number | null | undefined,
): string {
  return match({ mode, rate })
    .with({ mode: "git", rate: P.number }, ({ rate }) =>
      ngettext(
        msgid`Checks the branch for changes every ${rate} minute.`,
        `Checks the branch for changes every ${rate} minutes.`,
        rate,
      ),
    )
    .with({ mode: "git" }, () => t`Checks the branch for changes regularly.`)
    .with({ mode: "file-system", rate: P.number }, ({ rate }) =>
      ngettext(
        msgid`Checks the folder for changes every ${rate} minute.`,
        `Checks the folder for changes every ${rate} minutes.`,
        rate,
      ),
    )
    .with(
      { mode: "file-system" },
      () => t`Checks the folder for changes regularly.`,
    )
    .exhaustive();
}
