import { t } from "ttag";

import { UserAvatar } from "metabase/common/components/UserAvatar";
import { Box, Group, Text, Tooltip } from "metabase/ui";
import { getRelativeTime } from "metabase/utils/time-dayjs";
import type { RemoteSyncEditor } from "metabase-types/api";

import { getEditorName } from "../utils";

import S from "./EditorAvatars.module.css";

const MAX_VISIBLE_EDITORS = 3;

type EditorAvatarsProps = {
  editors: RemoteSyncEditor[];
};

/**
 * The avatars of the people who changed an item since the last push, the latest first, each with a tooltip saying
 * when they last changed it.
 */
export function EditorAvatars({ editors }: EditorAvatarsProps) {
  const visible = editors.slice(0, MAX_VISIBLE_EDITORS);
  const hiddenCount = editors.length - visible.length;

  return (
    <Group gap={0} wrap="nowrap" className={S.stack}>
      {visible.map((editor) => (
        <Tooltip
          key={editor.id}
          label={t`${getEditorName(editor)}, ${getRelativeTime(editor.last_changed_at)}`}
        >
          <Box className={S.item} aria-label={getEditorName(editor)}>
            <UserAvatar user={editor} className={S.avatar} />
          </Box>
        </Tooltip>
      ))}
      {hiddenCount > 0 && (
        <Text fz="xs" c="text-secondary" ml="xs">
          {`+${hiddenCount}`}
        </Text>
      )}
    </Group>
  );
}
