import { useFormikContext } from "formik";
import { type ComponentProps, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Popover,
  ScrollArea,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";
import { isObject } from "metabase-types/guards";

import { TextField, useFormReadOnly } from "../HttpActionForm";
import { getStaleTestResponseMessage } from "../HttpActionTestPanel";

import {
  type PickableResponse,
  type ResponseContainer,
  type ResponsePathKey,
  formatResponsePath,
} from "./utils";

// a list's items usually share their fields, and a long one would make a response near 1 MB slow to open
const MAX_LIST_ITEMS = 10;
const MAX_OBJECT_FIELDS = 100;
// each level is a nested list of its own, and a few KB of brackets nest deeper than the page can render
const MAX_PATH_KEYS = 20;

type ResponsePathFieldProps = ComponentProps<typeof TextField> & {
  response: PickableResponse;
  /** Whether the action asks for something else now than the test the response is from. */
  isStale: boolean;
};

/** A text field of a path in the response, which can also be picked from the last test's response. */
export function ResponsePathField({
  response,
  isStale,
  ...props
}: ResponsePathFieldProps) {
  const [isOpened, setIsOpened] = useState(false);
  const { setFieldValue } = useFormikContext();
  const readOnly = useFormReadOnly();

  const handlePick = (path: string) => {
    setFieldValue(props.name, path);
    setIsOpened(false);
  };

  return (
    <TextField
      {...props}
      rightSectionPointerEvents="all"
      rightSection={
        <Popover opened={isOpened} position="bottom-end" onChange={setIsOpened}>
          <Popover.Target>
            <ActionIcon
              variant="subtle"
              aria-label={t`Pick from the last test response`}
              disabled={readOnly}
              onClick={() => setIsOpened((opened) => !opened)}
            >
              <Icon name="click" />
            </ActionIcon>
          </Popover.Target>
          <Popover.Dropdown>
            <Stack gap="sm" p="sm" maw="32rem">
              {isStale && response.type === "fields" && (
                <Text c="text-secondary">{getStaleTestResponseMessage()}</Text>
              )}
              {response.type === "fields" ? (
                <ScrollArea.Autosize mah="24rem">
                  <HttpResponseFieldList
                    container={response.container}
                    keys={[]}
                    onPick={handlePick}
                  />
                </ScrollArea.Autosize>
              ) : (
                <Text maw="20rem">{response.message}</Text>
              )}
            </Stack>
          </Popover.Dropdown>
        </Popover>
      }
    />
  );
}

type HttpResponseFieldListProps = {
  container: ResponseContainer;
  /** The keys that lead to `container` from the body. */
  keys: ResponsePathKey[];
  onPick: (path: string) => void;
};

function HttpResponseFieldList({
  container,
  keys,
  onPick,
}: HttpResponseFieldListProps) {
  const entries: [ResponsePathKey, unknown][] = Array.isArray(container)
    ? container.slice(0, MAX_LIST_ITEMS).map((item, index) => [index, item])
    : Object.entries(container).slice(0, MAX_OBJECT_FIELDS);
  const size = Array.isArray(container)
    ? container.length
    : Object.keys(container).length;
  const hiddenCount = size - entries.length;
  const canOpenValues = keys.length + 1 < MAX_PATH_KEYS;

  return (
    <Stack gap={0}>
      {entries.map(([key, value]) => {
        const path = formatResponsePath([...keys, key]);
        const opened = canOpenValues && isObject(value) ? value : undefined;
        return (
          <Box key={key}>
            <Group gap="xs" wrap="nowrap">
              <UnstyledButton aria-label={path} onClick={() => onPick(path)}>
                <Text c="text-brand" fw="bold">
                  {typeof key === "number" ? `[${key}]` : key}
                </Text>
              </UnstyledButton>
              {opened === undefined && (
                <Text c="text-secondary" truncate>
                  {JSON.stringify(value)}
                </Text>
              )}
            </Group>
            {opened !== undefined && (
              <Box pl="md">
                <HttpResponseFieldList
                  container={opened}
                  keys={[...keys, key]}
                  onPick={onPick}
                />
              </Box>
            )}
          </Box>
        );
      })}
      {hiddenCount > 0 && (
        <Text c="text-secondary">
          {ngettext(
            msgid`and ${hiddenCount} more`,
            `and ${hiddenCount} more`,
            hiddenCount,
          )}
        </Text>
      )}
    </Stack>
  );
}
