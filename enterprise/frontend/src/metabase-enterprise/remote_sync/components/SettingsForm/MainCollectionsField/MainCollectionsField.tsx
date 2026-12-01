import { t } from "ttag";

import type { SyncableCollection } from "../../../types";
import { CollectionsField } from "../CollectionsField";

type MainCollectionsFieldProps = {
  collections: SyncableCollection[];
};

export function MainCollectionsField({
  collections,
}: MainCollectionsFieldProps) {
  return (
    <CollectionsField
      title={t`Collections to sync`}
      description={t`Library and transforms always sync.`}
      emptyMessage={t`There are no top-level collections yet.`}
      collections={collections}
    />
  );
}
