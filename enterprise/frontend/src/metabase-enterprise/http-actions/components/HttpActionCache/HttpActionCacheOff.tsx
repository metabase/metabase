import { jt, t } from "ttag";

import { useConfirmation } from "metabase/common/hooks";
import { Code, Stack, Text } from "metabase/ui";
import type { DataApp } from "metabase-types/api";

import { AffectedItemList } from "../ChangeConfirmModal";

// names in the SDK and its errors, which aren't translated
function getCodeName(name: string) {
  return <Code key={name}>{name}</Code>;
}

function getCacheOffMessage() {
  return jt`Apps that read this action on render (${getCodeName("useActionQuery")}, ${getCodeName("useActionInfiniteQuery")}) will get ${getCodeName("not-cacheable")} errors until they switch to ${getCodeName("useAction")}. To keep it nearly fresh, set 1 second instead.`;
}

type UseHttpActionCacheOffConfirmationOpts = {
  /** Whether the draft turns off the cache that the saved action has. */
  isTurningCacheOff: boolean;
  /** The apps that list the action. */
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
  const { modalContent, show } = useConfirmation();
  const save = () => {
    if (!isTurningCacheOff || apps.length === 0) {
      onSave();
      return;
    }
    show({
      title: t`Turn off the cache?`,
      message: (
        <Stack gap="xl">
          <AffectedItemList
            label={t`These apps list the action:`}
            items={apps}
          />
          <Text c="text-secondary">{getCacheOffMessage()}</Text>
        </Stack>
      ),
      confirmButtonText: t`Turn off and save`,
      onConfirm: onSave,
    });
  };

  return { save, cacheOffModal: modalContent };
}
