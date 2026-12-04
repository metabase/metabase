import { useState } from "react";
import { jt, t } from "ttag";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { Code, List, Stack, Text } from "metabase/ui";
import type { DataApp } from "metabase-types/api";

// names in the SDK and its errors, which aren't translated
function getCodeName(name: string) {
  return <Code key={name}>{name}</Code>;
}

function getCacheOffMessage() {
  return jt`Apps that read this action on render (${getCodeName("useActionQuery")}, ${getCodeName("useActionInfiniteQuery")}) will get ${getCodeName("not-cacheable")} errors until they switch to ${getCodeName("useAction")}. To keep it nearly fresh, set 1 second instead.`;
}

type UseHttpActionCacheOffConfirmationOpts = {
  /** Whether the draft turns off the cache that the saved action has, while `apps` list it. */
  isTurningCacheOff: boolean;
  apps: DataApp[];
  onSave: () => void;
};

/**
 * A save that confirms first when it turns off the cache that apps read on render, and its confirmation, which saves
 * once the admin confirms.
 */
export function useHttpActionCacheOffConfirmation({
  isTurningCacheOff,
  apps,
  onSave,
}: UseHttpActionCacheOffConfirmationOpts) {
  const [isConfirming, setIsConfirming] = useState(false);
  const save = () => {
    if (isTurningCacheOff) {
      setIsConfirming(true);
    } else {
      onSave();
    }
  };
  const cacheOffModal = isConfirming && (
    <ConfirmModal
      opened
      title={t`Turn off the cache?`}
      content={
        <Stack gap="sm">
          <Text>{t`These apps list the action:`}</Text>
          <List>
            {apps.map((app) => (
              <List.Item key={app.id}>{app.name}</List.Item>
            ))}
          </List>
        </Stack>
      }
      message={<Text c="text-secondary">{getCacheOffMessage()}</Text>}
      confirmButtonText={t`Turn off and save`}
      onConfirm={() => {
        setIsConfirming(false);
        onSave();
      }}
      onClose={() => setIsConfirming(false)}
    />
  );

  return { save, cacheOffModal };
}
