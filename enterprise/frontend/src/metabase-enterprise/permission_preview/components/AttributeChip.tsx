import { c } from "ttag";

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
      <Ellipsified
        tooltip={c("{0} is a user attribute's name, {1} is its value")
          .t`${name}: ${value}`}
      >
        <Text component="span" fw="bold" c="text-primary">
          {c("{0} is a user attribute's name, shown before its value")
            .t`${name}:`}
        </Text>
        <Text component="span" ml="xxs" c="text-primary">
          {value}
        </Text>
      </Ellipsified>
    </Flex>
  );
}
