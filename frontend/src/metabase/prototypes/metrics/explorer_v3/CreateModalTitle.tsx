import cx from "classnames";

import { Box, Group, Icon, Text, TextInput } from "metabase/ui";

import S from "./CreateModal.module.css";

/** Icon tile, title and the table the new item lives on. */
export function CreateModalTitle({
  icon,
  title,
  table,
  name,
  onNameChange,
}: {
  icon: "segment" | "ruler";
  title: string;
  table?: string;
  /** When given, the title is an editable name with `title` as placeholder. */
  name?: string;
  onNameChange?: (name: string) => void;
}) {
  return (
    <Group gap="sm" wrap="nowrap">
      <Box
        className={cx(S.titleIcon, icon === "ruler" ? S.measure : S.segment)}
      >
        <Icon name={icon} />
      </Box>
      <Box flex={1} miw="max-content">
        {onNameChange ? (
          <TextInput
            variant="unstyled"
            classNames={{ input: S.titleInput }}
            placeholder={title}
            value={name}
            onChange={(event) => onNameChange(event.currentTarget.value)}
          />
        ) : (
          <Text fw="bold" fz="lg" lh={1.2}>
            {title}
          </Text>
        )}
        {table && (
          <Text
            size="sm"
            c="text-secondary"
            mt={4}
            style={{ whiteSpace: "nowrap" }}
          >
            In the <strong>{table}</strong> table
          </Text>
        )}
      </Box>
    </Group>
  );
}
