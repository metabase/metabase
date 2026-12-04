import { jt, t } from "ttag";

import {
  Badge,
  Button,
  Flex,
  Icon,
  Text,
  Tooltip,
  useColorScheme,
} from "metabase/ui";

import { AddressBox } from "./AddressBox";
import { DelayedContent } from "./DelayedContent";
import { GroupPreviewInfo } from "./GroupPreviewInfo";
import S from "./PreviewToolbar.module.css";
import { PreviewedUserName } from "./PreviewedUserName";
import type { PreviewTarget } from "./types";

interface PreviewToolbarProps {
  target: PreviewTarget;
  isStarted: boolean;
  linkText: string;
  frameKey: string | null;
  onOpen: (item: string, linkText: string) => void;
  onGoHome: () => void;
  isExplainOpen: boolean;
  onToggleExplain: () => void;
}

/** Says whose view the frame shows and that it is read-only, above the address box. */
export function PreviewToolbar({
  target,
  isStarted,
  linkText,
  frameKey,
  onOpen,
  onGoHome,
  isExplainOpen,
  onToggleExplain,
}: PreviewToolbarProps) {
  // Dark mode keeps the bright yellow, where the warning surface would be a dark mustard
  const isDark = useColorScheme().resolvedColorScheme === "dark";

  return (
    <Flex
      role="status"
      aria-label={t`Previewing as`}
      wrap="wrap"
      align="flex-start"
      columnGap="md"
      rowGap="sm"
      px="lg"
      py="sm"
      bg={isDark ? "feedback-warning" : "background_surface-warning-strong"}
      bdrs="md"
    >
      {/* As tall as the controls, so a wrapped toolbar is 8 + 32 + 8 + 32 + 8. */}
      <Flex
        wrap="wrap"
        align="center"
        columnGap="md"
        rowGap="sm"
        mih="2rem"
        c={isDark ? "text-primary-inverse" : "text-primary"}
      >
        <Flex align="center" gap="sm">
          <Icon name="eye" c="inherit" />
          <Text fw="bold" c="inherit">
            {isStarted ? (
              getSentence(target)
            ) : (
              <DelayedContent>{t`Starting the preview…`}</DelayedContent>
            )}
          </Text>
        </Flex>
        <Tooltip
          label={t`Nothing you change here is saved. Previews are recorded in the audit log.`}
        >
          <Badge
            variant="outline"
            color="neutral"
            c="inherit"
          >{t`Read-only`}</Badge>
        </Tooltip>
        {target.kind === "group" && <GroupPreviewInfo />}
      </Flex>
      {/* Take the room that is left, and drop to a row of their own when narrower than 26rem. */}
      <Flex align="flex-start" flex="1000 1 26rem" gap="md" miw={0}>
        <Tooltip label={t`Back to all collections`}>
          <Button
            className={S.toolbarButton}
            aria-label={t`Back to all collections`}
            leftSection={<Icon name="home" />}
            onClick={onGoHome}
          />
        </Tooltip>
        <AddressBox linkText={linkText} frameKey={frameKey} onOpen={onOpen} />
        <Button
          // The toolbar's own white would hide the filled variant of an open panel
          className={isExplainOpen ? undefined : S.toolbarButton}
          variant={isExplainOpen ? "filled" : "default"}
          aria-pressed={isExplainOpen}
          disabled={!isStarted}
          onClick={onToggleExplain}
        >{t`Explain access`}</Button>
      </Flex>
    </Flex>
  );
}

function getSentence(target: PreviewTarget) {
  return target.kind === "user"
    ? jt`Previewing as ${<PreviewedUserName key="name" user={target.user} />}`
    : t`Previewing as a member of ${target.group.name}`;
}
