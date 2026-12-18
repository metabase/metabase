import { useField } from "formik";
import { useId } from "react";
import { t } from "ttag";

import { FormSwitch } from "metabase/forms";
import { Input } from "metabase/ui";
import type { CollectionItem } from "metabase-types/api";

type LibrarySwitchProps = {
  library: CollectionItem;
};

export function LibrarySwitch({ library }: LibrarySwitchProps) {
  const id = useId();
  const name = `collectionIds.${library.id}`;
  const [{ value: isSynced }] = useField<boolean>(name);

  return (
    <Input.Wrapper
      id={id}
      label={t`Sync the Library`}
      description={t`Syncs the semantic layer with its segments and measures, SQL snippets, data actions, and the glossary. Data apps always sync.`}
    >
      <FormSwitch
        id={id}
        name={name}
        label={isSynced ? t`Enabled` : t`Disabled`}
      />
    </Input.Wrapper>
  );
}
