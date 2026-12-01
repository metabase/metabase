import { t } from "ttag";

import type { SyncableCollection } from "../../../types";
import { CollectionsField } from "../CollectionsField";

type TenantCollectionsFieldProps = {
  collections: SyncableCollection[];
};

export function TenantCollectionsField({
  collections,
}: TenantCollectionsFieldProps) {
  return (
    <CollectionsField
      title={t`Shared tenant collections to sync`}
      emptyMessage={t`There are no shared tenant collections yet.`}
      collections={collections}
    />
  );
}
