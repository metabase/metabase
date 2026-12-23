import { useDisclosure } from "@mantine/hooks";
import { Fragment } from "react";
import { t } from "ttag";

import {
  ActionIcon,
  Button,
  Checkbox,
  Divider,
  Icon,
  Indicator,
  Popover,
  Stack,
  Tooltip,
} from "metabase/ui";

import type { ChangeType } from "../change-type";

import { getFilterGroups } from "./utils";

type ChangesFilterProps = {
  availableTypes: ChangeType[];
  selectedTypes: ChangeType[];
  onChange: (types: ChangeType[]) => void;
};

/** A button that opens the types to filter the changes by. With no type selected, nothing is filtered out. */
export function ChangesFilter({
  availableTypes,
  selectedTypes,
  onChange,
}: ChangesFilterProps) {
  const [isOpened, { toggle, close }] = useDisclosure();
  const hasFilters = selectedTypes.length > 0;
  const groups = getFilterGroups(availableTypes);

  const handleClear = () => {
    onChange([]);
    close();
  };

  return (
    <Popover opened={isOpened} position="bottom-end" onDismiss={close}>
      <Popover.Target>
        <Indicator size={8} offset={4} disabled={!hasFilters}>
          <Tooltip label={t`Filter by type`} disabled={isOpened}>
            <ActionIcon
              aria-label={t`Filter by type`}
              disabled={groups.length === 0}
              onClick={toggle}
            >
              <Icon name="filter" />
            </ActionIcon>
          </Tooltip>
        </Indicator>
      </Popover.Target>
      <Popover.Dropdown>
        <Stack p="md" gap="md" miw="12rem">
          <Checkbox.Group
            aria-label={t`Filter by type`}
            value={selectedTypes}
            onChange={(values) =>
              onChange(availableTypes.filter((type) => values.includes(type)))
            }
          >
            <Stack gap="sm">
              {groups.map((options, index) => (
                <Fragment key={options[0].type}>
                  {index > 0 && <Divider />}
                  {options.map(({ type, label }) => (
                    <Checkbox key={type} value={type} label={label} />
                  ))}
                </Fragment>
              ))}
            </Stack>
          </Checkbox.Group>
          {hasFilters && (
            <Button variant="subtle" size="compact-sm" onClick={handleClear}>
              {t`Clear filters`}
            </Button>
          )}
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
}
