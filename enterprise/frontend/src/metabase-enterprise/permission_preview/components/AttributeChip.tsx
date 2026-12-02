import { Ellipsified, Flex, Text } from "metabase/ui";

import S from "./AttributeChip.module.css";

interface AttributeChipProps {
  name: string;
  value: string;
}

/** One of a person's user attributes, read-only. */
export function AttributeChip({ name, value }: AttributeChipProps) {
  return (
    <Flex className={S.chip}>
      <Ellipsified tooltip={`${name} ${value}`}>
        <Text component="span" fw="bold" c="text-primary">
          {name}
        </Text>
        <Text component="span" ml="xxs" c="text-primary">
          {value}
        </Text>
      </Ellipsified>
    </Flex>
  );
}
