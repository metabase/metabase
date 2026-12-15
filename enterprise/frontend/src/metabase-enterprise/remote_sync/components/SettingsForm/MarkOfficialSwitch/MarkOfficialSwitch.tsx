import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";

export function MarkOfficialSwitch() {
  const id = useId();
  const [{ value: isMarkOfficial }] = useField<boolean>("markOfficial");

  return (
    <Input.Wrapper
      id={id}
      label={t`Mark synced content as official`}
      description={t`Synced collections become the Official collections. While this is on, other Official collections look like regular collections, search and Metabot count only synced content as official, and content moderation is hidden: verified items don't show as verified, and the Verify action isn't offered.`}
    >
      <FormSwitch
        id={id}
        name="markOfficial"
        label={isMarkOfficial ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
