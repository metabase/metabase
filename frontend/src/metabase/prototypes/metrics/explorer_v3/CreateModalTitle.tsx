import cx from "classnames";

import { Box, Group, Icon, Text } from "metabase/ui";

import S from "./CreateModal.module.css";

/** Icon tile, title and the table the new item lives on. */
export function CreateModalTitle({
  icon,
  title,
  table,
}: {
  icon: "segment" | "ruler";
  title: string;
  table?: string;
}) {
  return (
    <Group gap="sm" wrap="nowrap">
      <Box
        className={cx(S.titleIcon, icon === "ruler" ? S.measure : S.segment)}
      >
        <Icon name={icon} />
      </Box>
      <Box flex={1} miw="max-content">
        <Text fw="bold" fz="lg" lh={1.2}>
          {title}
        </Text>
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
