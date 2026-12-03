import { Button, Flex, Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";
export type Shortcut = {
  id: string;
  name: string;
  icon: IconName;
  action: () => void;
};

const DEFAULT_SHORTCUTS: Shortcut[] = [];

export function Shortcuts({
  shortcuts = DEFAULT_SHORTCUTS,
  className,
}: {
  shortcuts?: Shortcut[];
  className?: string;
}) {
  return (
    <Flex gap="sm" className={className} wrap="wrap">
      {shortcuts.map((shortcut) => (
        <Button
          key={shortcut.id}
          variant="light"
          onClick={shortcut.action}
          leftSection={<Icon name={shortcut.icon} />}
        >
          {shortcut.name}
        </Button>
      ))}
    </Flex>
  );
}
