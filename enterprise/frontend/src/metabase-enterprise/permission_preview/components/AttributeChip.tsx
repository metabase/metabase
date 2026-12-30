import { c, t } from "ttag";

import { Ellipsified, Flex, Text } from "metabase/ui";

import S from "./AttributeChip.module.css";

interface AttributeChipProps {
  name: string;
  /** `null` for an attribute without a value */
  value: string | null;
}

/** One of a person's user attributes, read-only. */
export function AttributeChip({ name, value }: AttributeChipProps) {
  const shownValue = value ?? t`No value`;

  return (
    <Flex className={S.chip} display="inline-flex">
      <Ellipsified
        tooltip={c("{0} is a user attribute's name, {1} is its value")
          .t`${name}: ${shownValue}`}
      >
        <Text component="span" fw="bold" c="text-primary">
          {c("{0} is a user attribute's name, shown before its value")
            .t`${name}:`}
        </Text>
        <Text
          component="span"
          ml="xxs"
          c={value === null ? "text-secondary" : "text-primary"}
        >
          {shownValue}
        </Text>
      </Ellipsified>
    </Flex>
  );
}
