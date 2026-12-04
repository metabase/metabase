import { type KeyboardEvent, useState } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import {
  ActionIcon,
  Badge,
  Button,
  Flex,
  Group,
  Icon,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";

import {
  SHORT_INPUT_WIDTH,
  getUrlWithoutScheme,
  isIdentifier,
} from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { HttpRequestValueStatusBadge } from "../HttpRequestValueTable";

type DeclaredNamesSectionProps = {
  label: string;
  description: string;
  addLabel: string;
  emptyMessage: string;
  /** The names the action declares. */
  names: string[];
  /** The names its placeholders use. */
  usedNames: string[];
  /** The names that have a value on this instance; undefined while they load. */
  setNames: ReadonlySet<string> | undefined;
  /** What a name falls back to while it isn't set, by name. */
  defaults?: Readonly<Record<string, string>>;
  errorMessages: string[];
  readOnly: boolean;
  onChange: (names: string[]) => void;
};

export function DeclaredNamesSection({
  label,
  description,
  addLabel,
  emptyMessage,
  names,
  usedNames,
  setNames,
  defaults,
  errorMessages,
  readOnly,
  onChange,
}: DeclaredNamesSectionProps) {
  const [newName, setNewName] = useState("");
  const [isNewNameInvalid, setIsNewNameInvalid] = useState(false);
  const undeclaredNames = usedNames.filter((name) => !names.includes(name));

  const addName = (name: string) => {
    if (!names.includes(name)) {
      onChange([...names, name]);
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key !== "Enter") {
      return;
    }
    event.preventDefault();
    const name = newName.trim();
    if (!isIdentifier(name)) {
      setIsNewNameInvalid(true);
      return;
    }
    addName(name);
    setNewName("");
  };

  return (
    <TitleSection
      label={label}
      description={description}
      withCard={false}
      asRegion
    >
      {names.length > 0 ? (
        <Flex component="ul" gap="sm" wrap="wrap" aria-label={label}>
          {names.map((name) => (
            <DeclaredNameChip
              key={name}
              name={name}
              isSet={setNames?.has(name)}
              defaultValue={defaults?.[name]}
              isUsed={usedNames.includes(name)}
              readOnly={readOnly}
              onRemove={() => onChange(names.filter((other) => other !== name))}
            />
          ))}
        </Flex>
      ) : (
        <Text c="text-secondary">{emptyMessage}</Text>
      )}
      {!readOnly && (
        <Stack gap="sm">
          <TextInput
            maw={SHORT_INPUT_WIDTH}
            value={newName}
            placeholder={addLabel}
            aria-label={addLabel}
            error={
              isNewNameInvalid &&
              t`A name starts with a letter and holds only letters, digits and underscores.`
            }
            onChange={(event) => {
              setNewName(event.target.value);
              setIsNewNameInvalid(false);
            }}
            onKeyDown={handleKeyDown}
          />
          {undeclaredNames.length > 0 && (
            <Group gap="sm">
              <Text c="text-secondary">{t`Used but not declared:`}</Text>
              {undeclaredNames.map((name) => (
                <Button
                  key={name}
                  size="compact-sm"
                  leftSection={<Icon name="add" />}
                  onClick={() => addName(name)}
                >
                  {name}
                </Button>
              ))}
            </Group>
          )}
        </Stack>
      )}
      <HttpActionErrorList messages={errorMessages} />
    </TitleSection>
  );
}

type DeclaredNameChipProps = {
  name: string;
  isSet: boolean | undefined;
  /** What the name falls back to while it isn't set. */
  defaultValue: string | undefined;
  isUsed: boolean;
  readOnly: boolean;
  onRemove: () => void;
};

function DeclaredNameChip({
  name,
  isSet,
  defaultValue,
  isUsed,
  readOnly,
  onRemove,
}: DeclaredNameChipProps) {
  return (
    <Group
      component="li"
      aria-label={name}
      gap="xs"
      wrap="nowrap"
      px="sm"
      py="xs"
      bd="1px solid var(--mb-color-border-neutral)"
      bdrs="xl"
    >
      <Text fw="bold">{name}</Text>
      {isSet !== undefined && (
        <DeclaredNameStatus isSet={isSet} defaultValue={defaultValue} />
      )}
      {!isUsed && (
        <Badge variant="light" color="neutral">
          {t`Not used`}
        </Badge>
      )}
      {!readOnly && (
        <ActionIcon
          size="sm"
          variant="subtle"
          aria-label={t`Remove ${name}`}
          onClick={onRemove}
        >
          <Icon name="close" />
        </ActionIcon>
      )}
    </Group>
  );
}

type DeclaredNameStatusProps = {
  isSet: boolean;
  defaultValue: string | undefined;
};

function DeclaredNameStatus({ isSet, defaultValue }: DeclaredNameStatusProps) {
  if (!isSet && defaultValue !== undefined) {
    return (
      <Badge variant="light" color="neutral">
        {t`Default: ${getUrlWithoutScheme(defaultValue)}`}
      </Badge>
    );
  }
  return <HttpRequestValueStatusBadge isSet={isSet} />;
}
