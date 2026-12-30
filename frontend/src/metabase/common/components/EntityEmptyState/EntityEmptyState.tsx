import { ForwardRefLink } from "metabase/common/components/Link";
import { Box, Button, Center, Icon, Stack, Text } from "metabase/ui";
import type { IconName } from "metabase-types/api";

type EntityEmptyStateProps = {
  icon: IconName;
  title: string;
  description: string;
  /** The button is left out without a label. */
  actionLabel?: string;
  /** Where the action button links to; give this or `onActionClick`. */
  actionUrl?: string;
  onActionClick?: () => void;
};

/** What a list of entities shows in place of its table when it holds nothing at all. */
export function EntityEmptyState({
  icon,
  title,
  description,
  actionLabel,
  actionUrl,
  onActionClick,
}: EntityEmptyStateProps) {
  const hasAction = actionLabel != null;

  return (
    <Stack
      align="center"
      gap="md"
      py="3rem"
      px="lg"
      ta="center"
      data-testid="entity-empty-state"
    >
      <Center w="4rem" h="4rem" bdrs="50%" bg="background_page-secondary">
        <Icon name={icon} size={32} c="text-secondary" />
      </Center>
      <Box>
        <Text fw="bold" role="status">
          {title}
        </Text>
        <Text c="text-secondary" maw="28rem">
          {description}
        </Text>
      </Box>
      {hasAction && actionUrl != null && (
        <Button component={ForwardRefLink} to={actionUrl} variant="filled">
          {actionLabel}
        </Button>
      )}
      {hasAction && actionUrl == null && onActionClick && (
        <Button variant="filled" onClick={onActionClick}>
          {actionLabel}
        </Button>
      )}
    </Stack>
  );
}
