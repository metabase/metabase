import { c } from "ttag";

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
        aria-hidden
        size={12}
        c={isPositive ? "feedback-positive" : "text-disabled"}
      />
      {getOutcomeLabel(isMatch, isInResultColumn)}
    </Flex>
  );
}

function getOutcomeLabel(isMatch: boolean, isInResultColumn: boolean) {
  if (isInResultColumn) {
    return isMatch
      ? c("Filter preview cell: the row stays in the step's result").t`Included`
      : c("Filter preview cell: the row is left out of the step's result")
          .t`Excluded`;
  }
  return isMatch
    ? c("Filter preview cell: the row matches this filter").t`Matches`
    : c("Filter preview cell: this filter removes the row").t`Excluded`;
}
