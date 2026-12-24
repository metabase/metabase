import { c } from "ttag";

import { Text } from "metabase/ui";

type DefaultFilterNoteProps = {
  /** The display name of the default filter, such as "Created At is in the previous 30 days". */
  filterName: string;
};

/** Says that the data shown is cut to the Table's default filter. */
export function DefaultFilterNote({ filterName }: DefaultFilterNoteProps) {
  return (
    <Text size="sm" c="text-secondary">
      {c(
        "{0} is a filter description like 'Created At is in the previous 30 days'",
      ).t`Showing rows where ${filterName}, the default filter for this table.`}
    </Text>
  );
}
