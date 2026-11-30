import { useCallback } from "react";
import { t } from "ttag";

import { getErrorStatus } from "metabase/api/client/errors";
import { useMetadataToasts } from "metabase/common/hooks";
import { useUpdateConformanceCloseRuleMutation } from "metabase-enterprise/api";
import type {
  ConformanceCloseRule,
  ConformanceGroupId,
} from "metabase-types/api";

/**
 * Saves or removes the close rule of a group and reports the result in a toast. The saved group refetches through
 * the API cache, so the card and the tree counts show the new rule.
 */
export function useCloseRule(groupId: ConformanceGroupId) {
  const [updateCloseRule, { isLoading: isSaving }] =
    useUpdateConformanceCloseRuleMutation();
  const { sendErrorToast, sendSuccessToast } = useMetadataToasts();

  const saveCloseRule = useCallback(
    async (rule: ConformanceCloseRule | null) => {
      const { error } = await updateCloseRule(
        rule != null ? { groupId, ...rule } : { groupId, mode: null },
      );

      if (error == null) {
        sendSuccessToast(
          rule != null
            ? t`Closed partitions updated`
            : t`All partitions are open`,
        );
      } else if (getErrorStatus(error) === 403) {
        sendErrorToast(
          t`You need permission to edit the metadata of all partitions of this table`,
        );
      } else {
        sendErrorToast(t`Failed to update closed partitions`);
      }
    },
    [groupId, updateCloseRule, sendErrorToast, sendSuccessToast],
  );

  return { saveCloseRule, isSaving };
}
