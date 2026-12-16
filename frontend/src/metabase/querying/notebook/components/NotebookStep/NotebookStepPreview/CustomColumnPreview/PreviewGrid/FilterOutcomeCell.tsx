import { t } from "ttag";

import { Flex, Icon } from "metabase/ui";

type FilterOutcomeCellProps = {
  isMatch: boolean;
  isInResultColumn: boolean;
};

export function FilterOutcomeCell({
  isMatch,
  isInResultColumn,
}: FilterOutcomeCellProps) {
  const isPositive = isMatch && isInResultColumn;
  return (
    <Flex component="span" align="center" gap="xs">
      <Icon
        name={isMatch ? "check" : "close"}
        size={12}
        c={isPositive ? "feedback-positive" : "text-disabled"}
      />
      {getOutcomeLabel(isMatch, isInResultColumn)}
    </Flex>
  );
}

function getOutcomeLabel(isMatch: boolean, isInResultColumn: boolean) {
  if (!isMatch) {
    return t`Excluded`;
  }
  return isInResultColumn ? t`Included` : t`Matches`;
}
