import { useMedia } from "react-use";
import { t } from "ttag";

import { Icon, Stack, Text, Tooltip, UnstyledButton } from "metabase/ui";
import type { GroupInfo } from "metabase-types/api";

import { formatList } from "../utils/format-list";
import { useMagicGroup } from "../utils/use-magic-group";

interface GroupPreviewInfoProps {
  group: GroupInfo;
}

/** What a group preview is, on hover or focus: it runs as a stand-in member. */
export function GroupPreviewInfo({ group }: GroupPreviewInfoProps) {
  const magicGroup = useMagicGroup(group);
  const isWide = useMedia("(min-width: 80rem)");
  const groupNames = formatList([
    ...new Set([group.name, magicGroup?.name ?? group.name]),
  ]);

  return (
    <Tooltip
      multiline
      position="top"
      w="20rem"
      events={{ hover: true, focus: true, touch: true }}
      label={
        <Stack gap="xs" py="xs">
          <Text fw="bold" c="inherit">{t`A stand-in, not a real user`}</Text>
          <Text c="inherit">
            {t`In ${groupNames} only.`}{" "}
            {t`Where a rule reads an attribute, it uses the value you pick.`}
          </Text>
          <Text c="inherit">{t`Real members may see more through their other groups.`}</Text>
        </Stack>
      }
    >
      <UnstyledButton
        mih="1.5rem"
        c="text-primary"
        display="flex"
        style={{ alignItems: "center", gap: "var(--mantine-spacing-xs)" }}
        aria-label={isWide ? undefined : t`How it works: group preview`}
      >
        <Icon name="info" />
        <Text
          component="span"
          fz="sm"
          c="inherit"
          style={{ whiteSpace: "nowrap" }}
        >
          {isWide ? t`How group preview works` : t`How it works`}
        </Text>
      </UnstyledButton>
    </Tooltip>
  );
}
