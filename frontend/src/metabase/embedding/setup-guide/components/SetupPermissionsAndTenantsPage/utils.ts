import type { TenantDraft } from "metabase/plugins/oss/tenants";
import { uuid } from "metabase/utils/uuid";

export const createEmptyTenantDraft = (
  index: number,
  draftId = uuid(),
): TenantDraft => ({
  draftId,
  name: `Tenant ${index}`,
  dataIsolationFieldValue: "",
  slug: `tenant-${index}`,
});
