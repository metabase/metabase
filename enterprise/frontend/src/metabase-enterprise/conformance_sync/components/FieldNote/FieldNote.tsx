import { msgid, ngettext } from "ttag";

import type { ConformanceFieldNoteProps } from "metabase/plugins";
import { Text } from "metabase/ui";

/** Says how many shards a change of a Shared Field reaches. Renders nothing for other fields. */
export function FieldNote({ field, table }: ConformanceFieldNoteProps) {
  const tenantGroup = table.conformance_group?.tenant_group;
  const tableCount =
    field.is_shared && tenantGroup ? tenantGroup.member_count : 0;

  if (tableCount === 0) {
    return null;
  }

  return (
    <Text c="text-secondary" data-testid="shared-field-note" pb="lg">
      {ngettext(
        msgid`This is a shared field. Changes to its name, description, type, and formatting apply to ${tableCount} shard.`,
        `This is a shared field. Changes to its name, description, type, and formatting apply to all ${tableCount} shards.`,
        tableCount,
      )}
    </Text>
  );
}
