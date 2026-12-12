import { useState } from "react";
import { t } from "ttag";

import { getFormattedTime } from "metabase/common/components/DateTime";
import { Button, Text } from "metabase/ui";
import { useInvalidateHttpActionCacheMutation } from "metabase-enterprise/api";
import type { WritebackActionId } from "metabase-types/api";

import { ChangeConfirmModal } from "../ChangeConfirmModal";

type HttpActionCacheClearButtonProps = {
  actionId: WritebackActionId;
  /** When the cache was last cleared; null or undefined when it never was. */
  invalidatedAt: string | null | undefined;
};

/**
 * Clears the result cache of a saved action on every server, after a confirmation, and says when it was last cleared.
 * The cache is runtime state, not the action's definition, so it can be cleared where the definition is read-only.
 */
export function HttpActionCacheClearButton({
  actionId,
  invalidatedAt,
}: HttpActionCacheClearButtonProps) {
  const [isConfirming, setIsConfirming] = useState(false);
  const [invalidateCache] = useInvalidateHttpActionCacheMutation();

  return (
    <>
      <Button onClick={() => setIsConfirming(true)}>{t`Clear cache`}</Button>
      {invalidatedAt !== null && invalidatedAt !== undefined && (
        <Text c="text-secondary">
          {t`Last cleared ${getFormattedTime(invalidatedAt)}`}
        </Text>
      )}
      {isConfirming && (
        <ChangeConfirmModal
          title={t`Clear the cache?`}
          message={t`Every server drops this action's stored results. The next calls reach the service.`}
          confirmButtonText={t`Clear cache`}
          successMessage={t`Cache cleared`}
          onConfirm={() => invalidateCache({ id: actionId }).unwrap()}
          onClose={() => setIsConfirming(false)}
        />
      )}
    </>
  );
}
