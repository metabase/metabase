import { useDisclosure } from "@mantine/hooks";
import { type FormEvent, useState } from "react";
import { t } from "ttag";

import {
  Autocomplete,
  Button,
  Group,
  Icon,
  type OptionsFilter,
  Popover,
  Stack,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import type { DataTestColumn } from "metabase-types/api";

import {
  CAST_TYPE_SUGGESTIONS,
  isColumnNameTaken,
} from "../TestFixtureEditor/utils";

import { TestFixtureColumnLabel } from "./TestFixtureColumnLabel";
import S from "./TestFixtureGrid.module.css";

type TestFixtureColumnMenuProps = {
  column: DataTestColumn;
  otherNames: string[];
  isRemovable: boolean;
  onChange: (column: DataTestColumn) => void;
  onRemove: () => void;
};

export function TestFixtureColumnMenu({
  column,
  otherNames,
  isRemovable,
  onChange,
  onRemove,
}: TestFixtureColumnMenuProps) {
  const [isOpened, { open, close }] = useDisclosure(false);
  const [isTypeListOpened, setIsTypeListOpened] = useState(false);
  const [name, setName] = useState(column.name);
  const [castType, setCastType] = useState(column.cast_type);

  const nameError = getColumnNameError(name, otherNames);
  const castTypeError =
    castType.trim() === "" ? t`Give the column a type.` : undefined;
  const isValid = nameError === undefined && castTypeError === undefined;

  const handleOpen = () => {
    setName(column.name);
    setCastType(column.cast_type);
    setIsTypeListOpened(false);
    open();
  };

  const handleSubmit = (event: FormEvent) => {
    event.preventDefault();
    if (isValid) {
      onChange({ name: name.trim(), cast_type: castType.trim() });
      close();
    }
  };

  const handleRemove = () => {
    close();
    onRemove();
  };

  return (
    <Popover
      returnFocus
      trapFocus
      closeOnEscape={!isTypeListOpened}
      opened={isOpened}
      onChange={(opened) => !opened && close()}
    >
      <Popover.Target>
        <UnstyledButton
          className={S.columnButton}
          w="100%"
          h="100%"
          px={12}
          ta="start"
          aria-label={t`Edit column ${column.name}`}
          onClick={isOpened ? close : handleOpen}
        >
          <Group wrap="nowrap" gap="xs" justify="space-between">
            <TestFixtureColumnLabel column={column} />
            <Icon name="chevrondown" size={12} c="text-secondary" />
          </Group>
        </UnstyledButton>
      </Popover.Target>
      <Popover.Dropdown className={S.columnMenu} p="md" w={280}>
        <form onSubmit={handleSubmit}>
          <Stack gap="md">
            <TextInput
              label={t`Name`}
              value={name}
              error={nameError}
              autoFocus
              onChange={(event) => setName(event.target.value)}
            />
            <Autocomplete
              label={t`Type`}
              description={t`Pick a type or write one your database understands.`}
              value={castType}
              data={CAST_TYPE_SUGGESTIONS}
              filter={filterCastTypes}
              comboboxProps={{ withinPortal: false }}
              error={castTypeError}
              classNames={{ input: S.castTypeInput }}
              onChange={setCastType}
              onDropdownOpen={() => setIsTypeListOpened(true)}
              onDropdownClose={() => setIsTypeListOpened(false)}
            />
            <Group justify="space-between">
              <Button
                variant="subtle"
                c="feedback-negative"
                leftSection={<Icon name="trash" />}
                disabled={!isRemovable}
                onClick={handleRemove}
              >{t`Remove`}</Button>
              <Button type="submit" variant="filled" disabled={!isValid}>
                {t`Done`}
              </Button>
            </Group>
          </Stack>
        </form>
      </Popover.Dropdown>
    </Popover>
  );
}

function getColumnNameError(name: string, otherNames: string[]) {
  const trimmedName = name.trim();
  if (trimmedName === "") {
    return t`Give the column a name.`;
  }
  if (isColumnNameTaken(trimmedName, otherNames)) {
    return t`Another column has this name.`;
  }
  return undefined;
}

const filterCastTypes: OptionsFilter = ({ options, search }) => {
  const query = search.trim().toLowerCase();
  if (CAST_TYPE_SUGGESTIONS.includes(query)) {
    return options;
  }
  return options.filter(
    (option) => "value" in option && option.value.includes(query),
  );
};
